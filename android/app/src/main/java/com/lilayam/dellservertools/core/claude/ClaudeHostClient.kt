package com.lilayam.dellservertools.core.claude

import com.lilayam.dellservertools.core.formatHostForUrl
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** An error answer from the agent; [code] is API.md's stable token (`unknown_device`, `bad_code`, …). */
class ClaudeApiException(val httpStatus: Int, val code: String, message: String) : IOException(message)

/** A folder's state as the agent reports it. */
enum class ClaudeHealth(val label: String) {
    ONLINE("Online"),
    INPUT_REQUIRED("Input req"),
    OFFLINE("Offline"),
    ;

    companion object {
        fun of(health: String): ClaudeHealth = when (health) {
            "ok" -> ONLINE
            "waiting" -> INPUT_REQUIRED
            else -> OFFLINE
        }
    }
}

data class ClaudeFolder(
    val name: String,
    val path: String,
    val health: ClaudeHealth,
    val detail: String,
    val autostart: Boolean,
    /** The session's claude.ai link; only offered while [ClaudeHealth.ONLINE]. */
    val link: String?,
    val screen: String,
) {
    /**
     * True when [link] goes to a running conversation. Otherwise it is the folder's Remote Control link
     * (`claude.ai/code?environment=…`, shown once every conversation there has ended or been archived),
     * which starts a new conversation.
     */
    val linkOpensSession: Boolean get() = link?.startsWith("https://claude.ai/code/session_") == true
}

data class ClaudeDefaults(val model: String, val effort: String)

data class ClaudeHostInfo(
    val agentVersion: String,
    val apiVersion: Int,
    val hostname: String,
    val defaults: ClaudeDefaults,
    val user: String?,
)

data class ClaudeFolders(val folders: List<ClaudeFolder>, val defaults: ClaudeDefaults, val user: String?)

/** The result of an action: claude-rc's exit [code] (2 from start = waiting for an answer) and output. */
data class ClaudeActionResult(val code: Int, val output: String, val status: ClaudeFolder)

data class ClaudeCreateResult(val output: String, val status: ClaudeFolder)

data class ClaudeUpdateCheck(val current: String, val latest: String?, val tag: String?, val available: Boolean)

data class ClaudeUpdateResult(val from: String, val to: String, val updated: Boolean, val output: String)

/** The answers a waiting session accepts (API.md, action `key`). */
enum class ClaudeKey(val wire: String, val label: String) {
    YES("y", "Yes"),
    NO("n", "No"),
    ONE("1", "1"),
    TWO("2", "2"),
    ENTER("enter", "↵"),
}

/**
 * The claude-rc agent's v1 API on a Linux PC (linux-agent/API.md), reached over Tailscale.
 * Every call is signed with the secret this phone handed over when it paired.
 */
class ClaudeHostClient(
    host: String,
    port: Int,
    private val deviceName: String,
    private val secretHex: String,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    val baseUrl: String = baseUrl(host, port)

    fun info(): ClaudeHostInfo = checked(ClaudeHostJson.info(JSONObject(request("GET", "/api/v1/info"))))

    fun folders(): ClaudeFolders = ClaudeHostJson.folders(JSONObject(request("GET", "/api/v1/folders")))

    fun start(folder: String) = action(folder, "start")

    fun stop(folder: String) = action(folder, "stop")

    fun restart(folder: String) = action(folder, "restart")

    fun log(folder: String) = action(folder, "log")

    fun sendKey(folder: String, key: ClaudeKey) = action(folder, "key", JSONObject().put("key", key.wire))

    fun setAutostart(folder: String, on: Boolean) = action(folder, "autostart", JSONObject().put("on", on))

    fun clone(repo: String): ClaudeCreateResult =
        ClaudeHostJson.create(JSONObject(request("POST", "/api/v1/create", JSONObject().put("kind", "clone").put("repo", repo.trim()))))

    fun newFolder(name: String): ClaudeCreateResult =
        ClaudeHostJson.create(JSONObject(request("POST", "/api/v1/create", JSONObject().put("kind", "new").put("name", name.trim()))))

    fun checkUpdate(): ClaudeUpdateCheck = ClaudeHostJson.updateCheck(JSONObject(request("GET", "/api/v1/update")))

    /** Host health and what each session uses; null from an agent older than 1.1.0, which has no stats. */
    fun stats(): ClaudeStats? = try {
        ClaudeStatsJson.stats(JSONObject(request("GET", "/api/v1/stats")))
    } catch (e: ClaudeApiException) {
        if (e.httpStatus == 404) null else throw e
    }

    fun update(): ClaudeUpdateResult = ClaudeHostJson.updateResult(JSONObject(request("POST", "/api/v1/update", JSONObject())))

    private fun action(folder: String, action: String, extra: JSONObject = JSONObject()): ClaudeActionResult {
        val body = JSONObject().put("folder", folder).put("action", action)
        extra.keys().forEach { body.put(it, extra.get(it)) }
        return ClaudeHostJson.action(JSONObject(request("POST", "/api/v1/action", body)))
    }

    private fun request(method: String, path: String, body: JSONObject? = null): String {
        val bytes = body?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val timestamp = clock().toString()
        val nonce = ClaudeSigner.newNonce()
        val headers = mapOf(
            "X-CC-Device" to deviceName,
            "X-CC-Timestamp" to timestamp,
            "X-CC-Nonce" to nonce,
            "X-CC-Signature" to ClaudeSigner.signature(secretHex, method, path, timestamp, nonce, bytes),
        )
        return send(baseUrl + path, method, if (body == null) null else bytes, headers)
    }

    companion object {
        const val API_VERSION = 1

        fun baseUrl(host: String, port: Int) = "http://${formatHostForUrl(host)}:$port"

        /**
         * Pairs this phone with the agent using the one-time code `claude-rc pair` printed. [secretHex] is
         * the new secret (from [ClaudeSigner.newSecret]); store it only once this returns.
         */
        fun pair(host: String, port: Int, deviceName: String, secretHex: String, code: String): ClaudeHostInfo {
            val body = JSONObject().put("deviceName", deviceName).put("secret", secretHex).put("code", code.trim())
            val text = send(baseUrl(host, port) + "/api/v1/pair", "POST", body.toString().toByteArray(Charsets.UTF_8), emptyMap())
            return checked(ClaudeHostJson.info(JSONObject(text)))
        }

        /** A newer agent may speak a newer API; refuse rather than misread it. */
        private fun checked(info: ClaudeHostInfo): ClaudeHostInfo {
            if (info.apiVersion != API_VERSION) {
                throw ClaudeApiException(0, "api_version",
                    "This PC's agent speaks API v${info.apiVersion}; this app knows v$API_VERSION. Update the app.")
            }
            return info
        }

        private fun send(url: String, method: String, body: ByteArray?, headers: Map<String, String>): String {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            // Starting a session waits for it (up to ~90 s on the agent); a clone can take longer.
            conn.readTimeout = 120_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Accept", "application/json")
            headers.forEach(conn::setRequestProperty)
            try {
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("X-Requested-With", "claude-rc-web")
                    conn.setFixedLengthStreamingMode(body.size)
                    conn.outputStream.use { it.write(body) }
                }
                val status = conn.responseCode
                val text = (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.use { it.readBytes().toString(Charsets.UTF_8) }
                    .orEmpty()
                if (status !in 200..299) {
                    val json = runCatching { JSONObject(text) }.getOrNull()
                    val message = json?.optString("error").orEmpty()
                    throw ClaudeApiException(status, json?.optString("code").orEmpty(),
                        message.ifBlank { "HTTP $status ${conn.responseMessage.orEmpty()}".trim() })
                }
                return text
            } finally {
                conn.disconnect()
            }
        }
    }
}

/** Parses the agent's JSON; kept apart from the client so it is testable on its own. */
object ClaudeHostJson {
    private fun JSONObject.nullableString(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

    fun defaults(o: JSONObject?) = ClaudeDefaults(o?.optString("model").orEmpty(), o?.optString("effort").orEmpty())

    fun folder(o: JSONObject) = ClaudeFolder(
        name = o.optString("name"),
        path = o.optString("path"),
        health = ClaudeHealth.of(o.optString("health")),
        detail = o.optString("detail"),
        autostart = o.optBoolean("autostart"),
        link = o.nullableString("link")?.takeIf { it.startsWith("https://claude.ai/") },
        screen = o.optString("screen"),
    )

    fun info(o: JSONObject) = ClaudeHostInfo(
        agentVersion = o.optString("agentVersion"),
        apiVersion = o.optInt("apiVersion"),
        hostname = o.optString("hostname"),
        defaults = defaults(o.optJSONObject("defaults")),
        user = o.nullableString("user"),
    )

    fun folders(o: JSONObject): ClaudeFolders {
        val a = o.optJSONArray("folders")
        val list = if (a == null) emptyList() else (0 until a.length()).map { folder(a.getJSONObject(it)) }
        return ClaudeFolders(list, defaults(o.optJSONObject("defaults")), o.nullableString("user"))
    }

    fun action(o: JSONObject) = ClaudeActionResult(o.optInt("code"), o.optString("output"), folder(o.getJSONObject("status")))

    fun create(o: JSONObject) = ClaudeCreateResult(o.optString("output"), folder(o.getJSONObject("status")))

    fun updateCheck(o: JSONObject) = ClaudeUpdateCheck(
        current = o.optString("current"),
        latest = o.nullableString("latest"),
        tag = o.nullableString("tag"),
        available = o.optBoolean("available"),
    )

    fun updateResult(o: JSONObject) = ClaudeUpdateResult(o.optString("from"), o.optString("to"), o.optBoolean("updated"), o.optString("output"))
}
