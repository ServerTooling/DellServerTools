package com.lilayam.dellservertools.desktop.storage

import com.lilayam.dellservertools.core.HostKeyStore
import com.lilayam.dellservertools.core.ServerProfile
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import org.json.JSONObject

/**
 * Where the app keeps its files: `%APPDATA%\DellServerTools` on Windows (the folder keeps its name from before the
 * rename, so saved servers stay), `~/.config/Benchyard` on Linux (never released under another name).
 */
object AppDirs {
    fun default(env: Map<String, String> = System.getenv(), home: String = System.getProperty("user.home")): File {
        val appData = env["APPDATA"]?.takeIf { it.isNotBlank() }
        val base = appData
            ?: env["XDG_CONFIG_HOME"]?.takeIf { it.isNotBlank() }
            ?: File(home, ".config").path
        return File(base, if (appData != null) "DellServerTools" else "Benchyard").also { it.mkdirs() }
    }
}

/** Writes through a temp file so a crash never leaves a half-written store. */
internal fun File.writeAtomically(text: String) {
    parentFile?.mkdirs()
    val tmp = File(parentFile, "$name.tmp")
    tmp.writeText(text)
    Files.move(tmp.toPath(), toPath(), StandardCopyOption.REPLACE_EXISTING)
}

/** Saved server profiles (no secrets) as JSON in the app-data folder. */
class ProfileStore(private val file: File) {
    fun load(): List<ServerProfile> = ServerProfile.listFromJson(file.takeIf { it.isFile }?.readText())
    fun save(profiles: List<ServerProfile>) = file.writeAtomically(ServerProfile.listToJson(profiles))
}

/** Approved SSH host keys and pinned TLS certificates (trust on first use). */
class TrustStore(private val file: File) : HostKeyStore {
    private fun read(): JSONObject = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())

    @Synchronized
    override fun fingerprintFor(hostId: String): String? = read().optString(hostId).takeIf { it.isNotEmpty() }

    @Synchronized
    override fun save(hostId: String, fingerprint: String) = file.writeAtomically(read().put(hostId, fingerprint).toString())

    companion object {
        fun tlsId(host: String, port: Int) = "tls:$host:$port"
    }
}

enum class SecretKind { PASSWORD, API_TOKEN, CLAUDE_DEVICE }

/** Turns a secret into bytes that are useless without the current user's login (DPAPI, the Linux keyring) or the dev key file. */
interface SecretProtector {
    fun protect(plain: ByteArray): ByteArray
    fun unprotect(protectedBytes: ByteArray): ByteArray
}

/**
 * Passwords and API token secrets, each protected by a [SecretProtector] and kept in `secrets.json`.
 * Secrets are never logged; a value that cannot be decrypted (other user, copied file) reads as absent.
 */
class SecretStore(private val file: File, private val protector: SecretProtector) {
    private fun read(): JSONObject = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
    private fun key(profileId: String, kind: SecretKind) = "$profileId:${kind.name}"

    @Synchronized
    fun load(profileId: String, kind: SecretKind): String? {
        val stored = read().optString(key(profileId, kind)).takeIf { it.isNotEmpty() } ?: return null
        return runCatching { String(protector.unprotect(Base64.getDecoder().decode(stored)), Charsets.UTF_8) }.getOrNull()
    }

    @Synchronized
    fun save(profileId: String, kind: SecretKind, value: String?) {
        val json = read()
        if (value.isNullOrEmpty()) {
            json.remove(key(profileId, kind))
        } else {
            val encrypted = protector.protect(value.toByteArray(Charsets.UTF_8))
            json.put(key(profileId, kind), Base64.getEncoder().encodeToString(encrypted))
        }
        file.writeAtomically(json.toString())
    }

    fun deleteAll(profileId: String) = SecretKind.entries.forEach { save(profileId, it, null) }

    companion object {
        /**
         * DPAPI on Windows; the keyring for an installed Linux copy ([KeyringProtector]); elsewhere (development and
         * the tests) the clearly weaker [FileKeyProtector], so a test never touches the real keyring.
         */
        fun forCurrentOs(dir: File): SecretStore = SecretStore(
            File(dir, "secrets.json"),
            when {
                System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true) -> DpapiProtector()
                com.lilayam.dellservertools.desktop.linux.LinuxInstall.installedLauncher() != null ->
                    KeyringProtector.choose(dir) { com.lilayam.dellservertools.desktop.linux.LibsecretKeyring() }
                else -> FileKeyProtector(File(dir, "dev-secret.key"))
            },
        )
    }
}
