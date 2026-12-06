package com.lilayam.dellservertools.desktop

import com.lilayam.dellservertools.core.HostKeyStore
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPairGenerator
import kotlin.concurrent.thread
import org.apache.sshd.common.cipher.BuiltinCiphers
import org.apache.sshd.common.kex.BuiltinDHFactories
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.mac.BuiltinMacs
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.ServerBuilder
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.shell.ShellFactory

/** Polls [check] until it holds or [timeoutMs] passes (the controllers work on background threads). */
fun waitFor(what: String, timeoutMs: Long = 10_000, check: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (runCatching(check).getOrDefault(false)) return
        Thread.sleep(25)
    }
    throw AssertionError("Timed out waiting for $what")
}

class MemoryHostKeys : HostKeyStore {
    val keys = mutableMapOf<String, String>()
    override fun fingerprintFor(hostId: String) = keys[hostId]
    override fun save(hostId: String, fingerprint: String) {
        keys[hostId] = fingerprint
    }
}

/**
 * In-process SSH server posing as an iDRAC6 (`legacyOnly`: SHA-1 DH group 1, ssh-rsa, CBC, like the real firmware)
 * or as a modern host. Its shell answers `racadm serveraction <x>` and records every command line it received.
 */
class FakeSsh(legacyOnly: Boolean) : AutoCloseable {
    val commands = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** Files stored through exec channels (`cat > 'path' && chmod 700 'path'`, as ScriptUpload does), by path. */
    val uploads = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    private val server = SshServer.setUpDefaultServer()

    init {
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = KeyPairProvider.wrap(KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair())
        if (legacyOnly) {
            server.keyExchangeFactories = listOf(ServerBuilder.DH2KEX.apply(BuiltinDHFactories.dhg1))
            server.cipherFactories = listOf(BuiltinCiphers.aes128cbc, BuiltinCiphers.tripledescbc)
            server.macFactories = listOf(BuiltinMacs.hmacsha1)
            server.signatureFactories = listOf(BuiltinSignatures.rsa)
        }
        server.passwordAuthenticator = PasswordAuthenticator { user, password, _ -> user == "root" && password == "calvin" }
        server.keyboardInteractiveAuthenticator = null
        server.shellFactory = ShellFactory { Shell() }
        server.commandFactory = CommandFactory { _, command -> Exec(command) }
        server.start()
    }

    val port: Int get() = server.port
    override fun close() = server.stop(true)

    private inner class Exec(private val command: String) : Command {
        private lateinit var input: InputStream
        private var exit: ExitCallback? = null
        override fun setInputStream(input: InputStream) { this.input = input }
        override fun setOutputStream(out: OutputStream) = Unit
        override fun setErrorStream(err: OutputStream) = Unit
        override fun setExitCallback(callback: ExitCallback) { exit = callback }
        override fun destroy(channel: ChannelSession) = Unit
        override fun start(channel: ChannelSession, env: Environment) {
            thread(isDaemon = true) {
                val path = Regex("^cat > '(.*)' && chmod 700 '.*'$").find(command)?.groupValues?.get(1)
                val body = runCatching { input.readBytes() }.getOrDefault(ByteArray(0))
                if (path != null) uploads[path] = body
                exit?.onExit(if (path != null) 0 else 127)
            }
        }
    }

    private inner class Shell : Command {
        private lateinit var input: InputStream
        private lateinit var output: OutputStream
        override fun setInputStream(input: InputStream) { this.input = input }
        override fun setOutputStream(output: OutputStream) { this.output = output }
        override fun setErrorStream(err: OutputStream) = Unit
        override fun setExitCallback(callback: ExitCallback) = Unit
        override fun destroy(channel: ChannelSession) = Unit
        override fun start(channel: ChannelSession, env: Environment) {
            thread(isDaemon = true) { runCatching { loop() } }
        }

        private fun write(text: String) {
            output.write(text.toByteArray())
            output.flush()
        }

        private fun loop() {
            write("\r\n/admin1-> ")
            val line = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return
                if (b == '\r'.code || b == '\n'.code) {
                    val command = line.toString().trim().also { line.clear() }
                    if (command.isEmpty()) continue
                    commands += command
                    val reply = if (command == "racadm serveraction powerstatus") "Server power status: ON"
                    else if (command.startsWith("racadm serveraction ")) "Server power operation initiated"
                    else "COMMAND PROCESSING FAILED"
                    write("\r\n$reply\r\n/admin1-> ")
                } else {
                    line.append(b.toChar())
                }
            }
        }
    }
}
