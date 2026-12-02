package com.lilayam.dellservertools.core.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ClaudeSignerTest {
    private val key = "00".repeat(31) + "01"
    private val nonce = "0123456789abcdef0123456789abcdef"

    // The test vectors in linux-agent/API.md, also checked by linux-agent/tests/test_devices.py.
    @Test
    fun `matches the agent's test vectors`() {
        assertEquals(
            "59d84bc5e6b63c56a772659ea718757221fa5c88feead674d89645d9fb387f5d",
            ClaudeSigner.signature(key, "POST", "/api/v1/action", "1700000000", nonce,
                """{"folder":"myproject","action":"start"}""".toByteArray()),
        )
        assertEquals(
            "6faa2cd1b0669e16284e2e914347f96ee5b49fed0d80e39e4dddd2034507c60e",
            ClaudeSigner.signature(key, "GET", "/api/v1/info", "1700000000", nonce, ByteArray(0)),
        )
    }

    @Test
    fun `method case doesn't matter, every other part does`() {
        val base = ClaudeSigner.signature(key, "GET", "/api/v1/info", "1", nonce, ByteArray(0))
        assertEquals(base, ClaudeSigner.signature(key, "get", "/api/v1/info", "1", nonce, ByteArray(0)))
        assertNotEquals(base, ClaudeSigner.signature(key, "GET", "/api/v1/folders", "1", nonce, ByteArray(0)))
        assertNotEquals(base, ClaudeSigner.signature(key, "GET", "/api/v1/info", "2", nonce, ByteArray(0)))
        assertNotEquals(base, ClaudeSigner.signature(key, "GET", "/api/v1/info", "1", nonce.reversed(), ByteArray(0)))
        assertNotEquals(base, ClaudeSigner.signature(key, "GET", "/api/v1/info", "1", nonce, byteArrayOf(1)))
    }

    @Test
    fun `new secrets and nonces have the agent's format and differ`() {
        val a = ClaudeSigner.newSecret()
        assertTrue(ClaudeSigner.isValidSecret(a))
        assertNotEquals(a, ClaudeSigner.newSecret())
        assertTrue(Regex("[0-9a-f]{32}").matches(ClaudeSigner.newNonce()))
    }

    @Test
    fun `a malformed secret is refused`() {
        assertThrows<IllegalArgumentException> { ClaudeSigner.signature("ABC", "GET", "/", "1", nonce, ByteArray(0)) }
    }
}
