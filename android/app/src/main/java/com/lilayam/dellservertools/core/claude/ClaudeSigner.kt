package com.lilayam.dellservertools.core.claude

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signs requests to the claude-rc agent as linux-agent/API.md ("Signing") specifies:
 * HMAC-SHA256 with the paired secret over METHOD, PATH, TIMESTAMP, NONCE and the body's SHA-256.
 */
object ClaudeSigner {
    private val random = SecureRandom()

    /** A new random 32-byte device secret, as the 64 lowercase hex characters the agent expects. */
    fun newSecret(): String = randomHex(32)

    /** A per-request nonce: 32 hex characters. */
    fun newNonce(): String = randomHex(16)

    fun signature(secretHex: String, method: String, path: String, timestamp: String, nonce: String, body: ByteArray): String {
        val message = listOf(method.uppercase(), path, timestamp, nonce, sha256Hex(body)).joinToString("\n")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hexToBytes(secretHex), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).toHex()
    }

    fun sha256Hex(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).toHex()

    fun isValidSecret(secretHex: String): Boolean = SECRET.matches(secretHex)

    private val SECRET = Regex("[0-9a-f]{64}")

    private fun randomHex(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).toHex()

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0 && hex.all { it in '0'..'9' || it in 'a'..'f' }) { "not lowercase hex" }
        return ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
