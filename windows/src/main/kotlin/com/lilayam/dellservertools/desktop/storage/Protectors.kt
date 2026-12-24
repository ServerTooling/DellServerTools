package com.lilayam.dellservertools.desktop.storage

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Windows DPAPI (CryptProtectData) bound to the signed-in user: the blob only decrypts under this
 * Windows account, with no key material for the app to store. JNA's `Crypt32Util` is the only reason
 * for the jna-platform dependency.
 */
class DpapiProtector : SecretProtector {
    override fun protect(plain: ByteArray): ByteArray = Crypt32Util.cryptProtectData(plain)
    override fun unprotect(protectedBytes: ByteArray): ByteArray = Crypt32Util.cryptUnprotectData(protectedBytes)
}

/**
 * AES-GCM with a 256-bit key from [keyBytes], read the first time a secret is protected or unprotected. The key's
 * home is what makes it safe: the Linux keyring ([KeyringProtector]) or a file ([FileKeyProtector]).
 */
open class AesGcmProtector(keyBytes: () -> ByteArray) : SecretProtector {
    private val key: SecretKeySpec by lazy { SecretKeySpec(keyBytes(), "AES") }

    override fun protect(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        return iv + cipher.doFinal(plain)
    }

    override fun unprotect(protectedBytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, protectedBytes.copyOfRange(0, 12))) }
        return cipher.doFinal(protectedBytes, 12, protectedBytes.size - 12)
    }
}

/**
 * The key in a file next to the data (owner-only permissions where the OS has them). That protects against casual
 * reading only, not against anyone who can read the folder: development and tests, and an installed Linux copy on a
 * desktop without a keyring (see [KeyringProtector]).
 */
class FileKeyProtector(keyFile: File) : AesGcmProtector({
    if (keyFile.isFile) {
        keyFile.readBytes()
    } else {
        ByteArray(32).also { SecureRandom().nextBytes(it) }.also { fresh ->
            keyFile.parentFile?.mkdirs()
            keyFile.writeBytes(fresh)
            runCatching { Files.setPosixFilePermissions(keyFile.toPath(), PosixFilePermissions.fromString("rw-------")) }
        }
    }
})

/** Where the Linux key lives: one item in the user's keyring (GNOME Keyring, KWallet, ... over the Secret Service). */
interface Keyring {
    /** The stored value, or null when there is none; throws when the keyring can't be asked (locked, no service). */
    fun lookup(): String?

    fun store(value: String)
}

/**
 * Linux's stand-in for DPAPI: the AES key lives in the user's keyring, unlocked with their login, so `secrets.json`
 * alone is useless. The key is made once ([KeyringProtector.choose]); after that a lookup that fails or finds nothing
 * is an error, never a new key, or every saved password would be lost the first time the keyring was locked.
 */
class KeyringProtector(keyring: Keyring) : AesGcmProtector({
    val stored = keyring.lookup() ?: throw IllegalStateException("The Dell Server Tools key is missing from the keyring")
    Base64.getDecoder().decode(stored)
}) {
    companion object {
        /** Remembers which home the key got, so a keyring that later fails to answer is never mistaken for a new one. */
        const val MARKER = "secret-backend"

        /**
         * The protector for an installed Linux copy in [dir]. The first start puts a new key in the keyring and writes
         * "keyring" to [MARKER]; without a usable keyring (a desktop without one) it writes "file" and the key goes to
         * a file, as in development. An existing key file without a marker (a development copy) keeps its key.
         */
        fun choose(dir: File, keyring: () -> Keyring): SecretProtector {
            val marker = File(dir, MARKER)
            val keyFile = File(dir, "dev-secret.key")
            return when (marker.takeIf { it.isFile }?.readText()?.trim()) {
                "keyring" -> KeyringProtector(keyring())
                "file" -> FileKeyProtector(keyFile)
                else -> {
                    if (keyFile.isFile) return FileKeyProtector(keyFile).also { marker.writeAtomically("file") }
                    val usable = runCatching {
                        val k = keyring()
                        if (k.lookup() == null) {
                            k.store(Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) }))
                        }
                        k
                    }.onFailure { com.lilayam.dellservertools.core.logs.AppLog.warn("secrets", "No usable keyring; the key goes to a file", it) }
                        .getOrNull()
                    if (usable != null) {
                        marker.writeAtomically("keyring")
                        KeyringProtector(usable)
                    } else {
                        marker.writeAtomically("file")
                        FileKeyProtector(keyFile)
                    }
                }
            }
        }
    }
}
