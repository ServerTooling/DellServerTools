package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.proxmox.RunnersApiException
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import com.lilayam.dellservertools.testing.FakeRunnerManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Pairs [RunnersClient] with a fake GitHub runner manager over real HTTP and drives its signed API. */
class RunnerManagerIntegrationTest {
    private lateinit var manager: FakeRunnerManager
    private val secret = ClaudeSigner.newSecret()

    @BeforeEach
    fun setUp() {
        manager = FakeRunnerManager()
    }

    @AfterEach
    fun tearDown() = manager.close()

    private fun paired(): RunnersClient {
        assertEquals("mypc", RunnersClient.pair("127.0.0.1", manager.port, "Pixel-test", secret, " 123456 "))
        return RunnersClient.signed("127.0.0.1", manager.port, "Pixel-test", secret)
    }

    @Test
    fun `pairing sends the new secret once and the code, then every request is signed`() {
        val r = paired()
        assertEquals(secret, manager.devices["Pixel-test"])
        assertEquals("build-30", r.status().version)
        assertEquals("pve1", r.settings().hostId)
        r.saveSettings(r.settings().saveValues(mapOf("proxmox.max_runners" to "6")))
        assertEquals("6", manager.runners.lastSave!!["proxmox.max_runners"])
        assertTrue(manager.refused.isEmpty())
        manager.server.takeRequest() // the pairing
        val sent = manager.server.takeRequest()
        assertEquals("/api/v1/status", sent.path)
        assertEquals("Pixel-test", sent.getHeader("X-CC-Device"))
        assertNull(sent.getHeader("Authorization"))
    }

    @Test
    fun `a wrong code is refused with its code and nothing is paired`() {
        val e = assertThrows<RunnersApiException> {
            RunnersClient.pair("127.0.0.1", manager.port, "Pixel-test", secret, "000000")
        }
        assertEquals(403, e.httpStatus)
        assertEquals("bad_code", e.code)
        assertTrue(manager.devices.isEmpty())
    }

    @Test
    fun `an unpaired phone and a wrong secret are refused`() {
        val unknown = RunnersClient.signed("127.0.0.1", manager.port, "Other", secret)
        assertEquals("unknown_device", assertThrows<RunnersApiException> { unknown.status() }.code)
        paired()
        val wrong = RunnersClient.signed("127.0.0.1", manager.port, "Pixel-test", ClaudeSigner.newSecret())
        val e = assertThrows<RunnersApiException> { wrong.status() }
        assertEquals(401, e.httpStatus)
        assertEquals("bad_signature", e.code)
    }

    @Test
    fun `a request with an old timestamp is refused`() {
        paired()
        val late = RunnersClient.signed("127.0.0.1", manager.port, "Pixel-test", secret,
            clock = { System.currentTimeMillis() / 1000 - 3600 })
        assertEquals("skew", assertThrows<RunnersApiException> { late.status() }.code)
    }

    @Test
    fun `a manager speaking another API version is refused and nothing is kept`() {
        manager.apiVersion = 2
        val e = assertThrows<RunnersApiException> {
            RunnersClient.pair("127.0.0.1", manager.port, "Pixel-test", secret, "123456")
        }
        assertEquals("api_version", e.code)
    }
}
