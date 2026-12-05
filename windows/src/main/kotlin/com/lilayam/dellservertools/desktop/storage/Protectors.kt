package com.lilayam.dellservertools.desktop.storage

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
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
 * Development-only fallback for non-Windows hosts: AES-GCM with a random key kept next to the data
 * (owner-only permissions where the OS has them). That protects against casual reading only, not
 * against anyone who can read the folder, which is why the shipped Windows app uses [DpapiProtector].
 * TODO: Linux/macOS desktop builds would need libsecret / Keychain if they are ever shipped.
 */
class FileKeyProtector(private val keyFile: File) : SecretProtector {
    private val key: SecretKeySpec by lazy {
        val bytes = if (keyFile.isFile) {
            keyFile.readBytes()
        } else {
            ByteArray(32).also { SecureRandom().nextBytes(it) }.also { fresh ->
                keyFile.parentFile?.mkdirs()
                keyFile.writeBytes(fresh)
                runCatching { Files.setPosixFilePermissions(keyFile.toPath(), PosixFilePermissions.fromString("rw-------")) }
            }
        }
        SecretKeySpec(bytes, "AES")
    }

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
