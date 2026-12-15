package com.lilayam.dellservertools.core

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException

/**
 * Retries a request whose connection never got made: the name didn't resolve, or the connect was refused or had no
 * route. Such a request never reached the server, so sending it again is safe for any method.
 *
 * These failures are often only a moment long. Right after the phone comes back to the app, or a PC wakes from sleep,
 * the network (and Tailscale's MagicDNS) can answer "no address" for a second or two before it works again; without a
 * retry that moment showed as "Can't reach the PC". A read timeout or a cut-off answer is never retried here: the
 * server may have acted on it.
 */
object NetRetry {
    /**
     * Tries at 0, 0.5, 2 and 5 s. Android keeps a failed lookup for 2 s, so the later tries ask again; a PC that is
     * really off still shows its error within about 5 s.
     */
    val DEFAULT_DELAYS_MS: List<Long> = listOf(500, 1_500, 3_000)

    /** True when [e] (or a cause) means no connection was made, so nothing was sent. */
    fun neverConnected(e: Throwable): Boolean = generateSequence(e) { it.cause }.any {
        it is UnknownHostException || it is ConnectException || it is NoRouteToHostException
    }

    fun <T> retry(
        delaysMs: List<Long> = DEFAULT_DELAYS_MS,
        sleep: (Long) -> Unit = Thread::sleep,
        block: () -> T,
    ): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: Exception) {
                if (attempt >= delaysMs.size || !neverConnected(e)) throw e
                sleep(delaysMs[attempt++])
            }
        }
    }
}
