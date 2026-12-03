package com.lilayam.dellservertools.core

import java.net.InetSocketAddress
import java.net.Socket

/**
 * Whether a saved server answers at all: a plain TCP connect to the port the app uses for it, no login and no
 * request, so the home screen can show ONLINE/OFFLINE without spending credentials or waking anything up.
 */
object Reachability {
    const val DEFAULT_TIMEOUT_MS = 2_000

    fun isReachable(host: String, port: Int, timeoutMs: Int = DEFAULT_TIMEOUT_MS): Boolean =
        if (host.isBlank() || port !in 1..65535) {
            false
        } else {
            try {
                Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
                true
            } catch (_: Exception) {
                false
            }
        }
}
