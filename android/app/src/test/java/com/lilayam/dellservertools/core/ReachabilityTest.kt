package com.lilayam.dellservertools.core

import java.net.ServerSocket
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReachabilityTest {
    @Test
    fun listeningPortIsReachable() {
        ServerSocket(0).use { server ->
            assertTrue(Reachability.isReachable("127.0.0.1", server.localPort))
        }
    }

    @Test
    fun closedPortIsNot() {
        val port = ServerSocket(0).use { it.localPort }
        assertFalse(Reachability.isReachable("127.0.0.1", port))
    }

    @Test
    fun blankHostOrBadPortIsNotTried() {
        assertFalse(Reachability.isReachable("", 22))
        assertFalse(Reachability.isReachable("127.0.0.1", 0))
        assertFalse(Reachability.isReachable("127.0.0.1", 70_000))
    }
}
