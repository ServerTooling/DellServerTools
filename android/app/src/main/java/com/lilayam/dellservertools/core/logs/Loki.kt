package com.lilayam.dellservertools.core.logs

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where logs go: Grafana Loki's base URL, the basic-auth user (Grafana Cloud's numeric one; blank sends the token as a
 * bearer token) and an access policy token with logs:write. Entered once in the app; the same three go to each Linux
 * PC's agent and can fill a runner manager's settings.
 */
data class LokiSettings(val url: String, val user: String, val token: String) {
    val configured: Boolean get() = url.isNotBlank() && token.isNotBlank()

    companion object {
        private val userRe = Regex("""[A-Za-z0-9._@-]{0,64}""")
        private val tokenRe = Regex("""[\x21-\x7e]{1,2048}""")

        /** Null when fine, else what to fix. The same rules as the agent's (linux-agent/API.md "Logs"). */
        fun problem(url: String, user: String, token: String): String? {
            val u = runCatching { URI(url.trim()) }.getOrNull()
            val local = u?.host in setOf("127.0.0.1", "localhost", "::1", "[::1]")
            return when {
                u == null || u.host.isNullOrBlank() || u.userInfo != null || u.query != null || u.fragment != null ||
                    url.trim().length > 300 -> "Enter the Loki URL, such as https://logs-prod-000.grafana.net."
                u.scheme != "https" && !(u.scheme == "http" && local) -> "The Loki URL must start with https://."
                !userRe.matches(user.trim()) -> "The user is Grafana Cloud's number for Loki, or empty."
                !tokenRe.matches(token.trim()) -> "Paste the access policy token (logs:write)."
                else -> null
            }
        }

        fun normalized(url: String, user: String, token: String) =
            LokiSettings(url.trim().trimEnd('/'), user.trim(), token.trim())
    }
}

/** Builds and sends Loki push requests. */
object LokiPush {
    const val SERVICE = "dellservertools-app"

    /** One stream per level, labelled like the other components' (service, host); the source starts each line. */
    fun payload(entries: List<LogEntry>, host: String): String {
        val streams = JSONArray()
        entries.groupBy { it.level }.forEach { (level, es) ->
            val values = JSONArray()
            es.forEach { values.put(JSONArray().put(it.timeNanos.toString()).put("[${it.source}] ${it.message}")) }
            streams.put(JSONObject()
                .put("stream", JSONObject().put("service", SERVICE).put("host", host).put("level", level.wire))
                .put("values", values))
        }
        return JSONObject().put("streams", streams).toString()
    }

    /** The HTTP status, or throws IOException when Loki can't be reached. */
    fun send(s: LokiSettings, body: String, open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }): Int {
        val conn = open(URL(s.url + "/loki/api/v1/push"))
        conn.requestMethod = "POST"
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Content-Type", "application/json")
        val auth = if (s.user.isNotBlank()) {
            "Basic " + Base64.getEncoder().encodeToString("${s.user}:${s.token}".toByteArray(Charsets.UTF_8))
        } else {
            "Bearer ${s.token}"
        }
        conn.setRequestProperty("Authorization", auth)
        val bytes = body.toByteArray(Charsets.UTF_8)
        try {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            // Read and drop the answer so the connection can be reused; never logged (it may echo a line).
            runCatching { (if (status in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes() } }
            return status
        } finally {
            conn.disconnect()
        }
    }
}

/** What the last round did, for the Logs screen. */
data class ShipResult(val sent: Int, val waiting: Int, val error: String?)

/**
 * Sends what [spool] holds, oldest first, [batch] lines a round. Lines leave the spool only once Loki took them or
 * refused them for good (4xx but 429): refused lines would fail the same way every time and stall shipping.
 */
class LogShipper(
    private val spool: LogSpool,
    private val host: String,
    private val send: (LokiSettings, String) -> Int = { s, b -> LokiPush.send(s, b) },
) {
    fun shipOnce(s: LokiSettings, maxRounds: Int = 5): ShipResult {
        if (!s.configured) return ShipResult(0, spool.size(), null)
        var sent = 0
        repeat(maxRounds) {
            val batch = spool.peek(BATCH)
            if (batch.isEmpty()) return ShipResult(sent, 0, null)
            val status = try {
                send(s, LokiPush.payload(batch, host))
            } catch (e: IOException) {
                return ShipResult(sent, spool.size(), "Loki could not be reached.")
            }
            when {
                status in 200..299 -> { spool.drop(batch.size); sent += batch.size }
                status == 429 || status >= 500 -> return ShipResult(sent, spool.size(), "Loki did not answer ($status).")
                else -> {
                    spool.drop(batch.size)
                    return ShipResult(sent, spool.size(), when (status) {
                        401 -> "Loki refused the user or token (401)."
                        403 -> "The token can't write logs (403)."
                        else -> "Loki refused the lines ($status)."
                    })
                }
            }
        }
        return ShipResult(sent, spool.size(), null)
    }

    companion object {
        const val BATCH = 200
    }
}
