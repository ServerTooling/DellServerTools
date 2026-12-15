package com.lilayam.dellservertools.core

import com.lilayam.dellservertools.core.claude.ClaudeApiException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class NetRetryTest {
    private val slept = mutableListOf<Long>()

    private fun <T> retry(block: () -> T): T = NetRetry.retry(sleep = { slept += it }, block = block)

    @Test
    fun `a name that resolves again a moment later is retried, not shown as an error`() {
        var calls = 0
        val result = retry {
            if (++calls < 3) {
                // What the phone logged when the app came back: the lookup briefly answers "no address".
                throw UnknownHostException("Unable to resolve host \"mypc\": No address associated with hostname")
            }
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, calls)
        assertEquals(listOf(500L, 1_500L), slept)
    }

    @Test
    fun `refused and unroutable connects are retried too, also when wrapped`() {
        var calls = 0
        retry {
            when (++calls) {
                1 -> throw ConnectException("Connection refused")
                2 -> throw IOException("wrapped", NoRouteToHostException("No route to host"))
                else -> Unit
            }
        }
        assertEquals(3, calls)
    }

    @Test
    fun `gives up after the last delay with the last error`() {
        var calls = 0
        val e = assertThrows<UnknownHostException> { retry<Unit> { calls++; throw UnknownHostException("mypc") } }
        assertEquals("mypc", e.message)
        assertEquals(4, calls)
        assertEquals(NetRetry.DEFAULT_DELAYS_MS, slept)
    }

    @Test
    fun `anything that may have reached the server is never sent twice`() {
        for (failure in listOf(
            SocketTimeoutException("Read timed out"),
            IOException("The PC's answer was cut off."),
            ClaudeApiException(500, "", "boom"),
        )) {
            var calls = 0
            assertThrows<IOException> { retry<Unit> { calls++; throw failure } }
            assertEquals(1, calls, "$failure")
        }
        assertTrue(slept.isEmpty())
    }

    @Test
    fun `neverConnected looks through causes`() {
        assertTrue(NetRetry.neverConnected(RuntimeException(UnknownHostException("x"))))
        assertFalse(NetRetry.neverConnected(SocketTimeoutException("connect timed out")))
    }
}
