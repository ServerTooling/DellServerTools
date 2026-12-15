package com.lilayam.dellservertools.core.proxmox

import com.lilayam.dellservertools.core.NetRetry
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.formatHostForUrl
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject

/** [code] is the GitHub runner manager's stable token (`bad_code`, `unknown_device`, `not_owner`, ...); else empty. */
class RunnersApiException(val httpStatus: Int, message: String, val code: String = "") : IOException(message)

data class RunnerRow(
    val id: Int,
    val name: String,
    val status: String,
    val pool: String,
    val owner: String,
    val age: String,
    /** The runner's tags, the same on Proxmox and on a PC; the job's repo, PR, workflow and run once it has one. */
    val tags: List<String> = emptyList(),
    /** Cores in use, memory in use and its limit (bytes); 0 when the service doesn't report them. */
    val cores: Double = 0.0,
    val mem: Long = 0,
    val maxMem: Long = 0,
) {
    /** The job it runs, read from its tags as on the Proxmox container cards. */
    val job: RunnerJob? get() = RunnerJob.fromTags(tags)

    /** The tags left once the job's own are spelled out by [job]. */
    val otherTags: List<String> get() = if (job != null) tags.filterNot(RunnerJob::isJobTag) else tags

    /** "1.3 cores · 1.0 GiB / 8.0 GiB", or null when the service sent no usage. */
    val usage: String?
        get() = listOfNotNull(
            if (cores > 0) "%.1f cores".format(java.util.Locale.ROOT, cores) else null,
            if (maxMem > 0) "${Format.bytes(mem)} / ${Format.bytes(maxMem)}" else null,
        ).joinToString(" · ").ifEmpty { null }
}

/** What `pve-runners status` reports. */
data class RunnersStatus(
    val version: String,
    val host: String,
    val max: Int,
    val runners: List<RunnerRow>,
    val pending: List<String>,
    val storage: String,
    val warnings: List<String>,
)

/**
 * One input of the settings form. [kind] is text, number, bool, select or secret; a secret's value is
 * never sent by the service, only whether it is [set]. Booleans are "true"/"false".
 */
data class RunnerSetting(
    val name: String,
    val label: String,
    val help: String,
    val kind: String,
    val value: String,
    val options: List<String>,
    val set: Boolean,
)

data class SettingsGroup(val id: String, val title: String, val fields: List<RunnerSetting>)

data class RunnersSettings(
    val hostId: String,
    val sections: List<SettingsGroup>,
    val pools: List<SettingsGroup>,
    val targets: List<SettingsGroup>,
) {
    val allFields: List<RunnerSetting> get() = (sections + pools + targets).flatMap { it.fields }

    fun value(name: String): String? = allFields.firstOrNull { it.name == name }?.value

    /**
     * The body of a save. The service treats a missing field as emptied, so it gets every field as
     * shown with [edits] applied; a secret is sent only when typed (blank keeps the stored one).
     */
    fun saveValues(edits: Map<String, String>, newPool: String = ""): Map<String, String> {
        val values = linkedMapOf<String, String>()
        for (f in allFields) {
            values[f.name] = edits[f.name] ?: if (f.kind == "secret") "" else f.value
        }
        for ((k, v) in edits) if (k.endsWith("_clear")) values[k] = v
        if (newPool.isNotBlank()) values["new_pool"] = newPool.trim()
        return values
    }
}

data class ActionRun(val running: Boolean, val output: String, val error: String, val started: String, val ended: String)

/** A CLI command the service runs in the background, like the page's buttons. */
data class RunnerAction(
    val name: String,
    val label: String,
    val help: String,
    val group: String,
    val args: List<String>,
    val confirm: String,
    val last: ActionRun?,
)

/**
 * pve-runners' JSON API. On a Proxmox host it serves the node's certificate, so the pin the user approved for
 * the Proxmox API covers it too, and it takes the same Proxmox credentials. The GitHub runner manager on a
 * Linux PC serves the same API over Tailscale and takes requests signed with the secret the phone paired with
 * ([signed]).
 */
class RunnersClient private constructor(
    val baseUrl: String,
    private val call: (method: String, path: String, body: JSONObject?) -> String,
) {
    constructor(proxmox: ProxmoxClient, host: String, port: Int) :
        this("https://${formatHostForUrl(host)}:$port/api/v1", proxmoxCall(proxmox, host, port))

    fun status(): RunnersStatus = RunnersJson.status(JSONObject(request("GET", "/status")))

    fun settings(): RunnersSettings = RunnersJson.settings(JSONObject(request("GET", "/settings")))

    /** Saves and restarts the service; a validation error comes back as a [RunnersApiException] (422). */
    fun saveSettings(values: Map<String, String>) {
        request("PUT", "/settings", JSONObject().put("values", JSONObject(values)))
    }

    fun actions(): List<RunnerAction> {
        val array = JSONArray(request("GET", "/actions"))
        return (0 until array.length()).map { RunnersJson.action(array.getJSONObject(it)) }
    }

    fun action(name: String): RunnerAction = RunnersJson.action(JSONObject(request("GET", "/actions/${enc(name)}")))

    /** Starts an action; one already running is not started twice and comes back as it is (409). */
    fun runAction(name: String, args: Map<String, String>): RunnerAction {
        val body = JSONObject().put("args", JSONObject(args))
        return try {
            RunnersJson.action(JSONObject(request("POST", "/actions/${enc(name)}", body)))
        } catch (e: RunnersApiException) {
            if (e.httpStatus != 409) throw e
            action(name)
        }
    }

    /**
     * A one-time link that starts adding [name] (an org, or the user's own account when [org] is false) in
     * the browser, where the GitHub App gets created on github.com. It works once, for a few minutes.
     */
    fun addTargetLink(name: String, org: Boolean): String {
        val body = JSONObject().put(if (org) "org" else "user", name.trim())
        return JSONObject(request("POST", "/targets", body)).getString("url")
    }

    private fun request(method: String, path: String, body: JSONObject? = null): String = call(method, path, body)

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    companion object {
        const val API_VERSION = 1

        fun managerUrl(host: String, port: Int) = "http://${formatHostForUrl(host)}:$port"

        /** A paired GitHub runner manager; every request is signed as linux-agent/API.md specifies. */
        fun signed(host: String, port: Int, deviceName: String, secretHex: String,
                   clock: () -> Long = { System.currentTimeMillis() / 1000 }): RunnersClient {
            val root = managerUrl(host, port)
            return RunnersClient("$root/api/v1") { method, path, body ->
                val full = "/api/v1$path"
                val bytes = body?.toString()?.toByteArray(Charsets.UTF_8)
                val timestamp = clock().toString()
                val nonce = ClaudeSigner.newNonce()
                val headers = mapOf(
                    "X-CC-Device" to deviceName,
                    "X-CC-Timestamp" to timestamp,
                    "X-CC-Nonce" to nonce,
                    "X-CC-Signature" to ClaudeSigner.signature(secretHex, method, full, timestamp, nonce,
                        bytes ?: ByteArray(0)),
                )
                plainSend(root + full, method, bytes, headers)
            }
        }

        /**
         * Pairs with a runner manager using the one-time code `gh-runner-manager pair` printed, and returns its
         * host ID. Keep [secretHex] (from [ClaudeSigner.newSecret]) only once this returns.
         */
        fun pair(host: String, port: Int, deviceName: String, secretHex: String, code: String): String {
            val body = JSONObject().put("deviceName", deviceName).put("secret", secretHex).put("code", code.trim())
            val info = JSONObject(plainSend(managerUrl(host, port) + "/api/v1/pair", "POST",
                body.toString().toByteArray(Charsets.UTF_8), emptyMap()))
            // A newer manager may speak a newer API; refuse rather than misread it.
            val version = info.optInt("apiVersion")
            if (version != API_VERSION) {
                throw RunnersApiException(0, "This runner manager speaks API v$version; this app knows " +
                    "v$API_VERSION. Update the app.", "api_version")
            }
            return info.optString("hostId")
        }

        private fun plainSend(url: String, method: String, body: ByteArray?, headers: Map<String, String>): String =
            NetRetry.retry {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                exchange(conn, method, body, headers)
            }

        private fun proxmoxCall(proxmox: ProxmoxClient, host: String, port: Int):
            (String, String, JSONObject?) -> String {
            val base = "https://${formatHostForUrl(host)}:$port/api/v1"
            fun once(method: String, path: String, body: JSONObject?): String = NetRetry.retry {
                val conn = URL(base + path).openConnection() as HttpsURLConnection
                conn.sslSocketFactory = proxmox.tls.socketFactory
                conn.hostnameVerifier = proxmox.tls.hostnameVerifier
                exchange(conn, method, body?.toString()?.toByteArray(Charsets.UTF_8),
                    mapOf("Authorization" to proxmox.runnersAuthorization()))
            }
            return { method, path, body ->
                try {
                    once(method, path, body)
                } catch (e: RunnersApiException) {
                    // Tickets expire after two hours; log in again once, as the Proxmox client does.
                    if (e.httpStatus == 401 && proxmox.canRenewLogin) {
                        proxmox.login()
                        once(method, path, body)
                    } else {
                        throw e
                    }
                }
            }
        }

        private fun exchange(conn: HttpURLConnection, method: String, body: ByteArray?, headers: Map<String, String>): String {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Accept", "application/json")
            headers.forEach(conn::setRequestProperty)
            try {
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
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
                    throw RunnersApiException(status,
                        message.ifBlank { "HTTP $status ${conn.responseMessage.orEmpty()}".trim() },
                        json?.optString("code").orEmpty())
                }
                return text
            } finally {
                conn.disconnect()
            }
        }
    }
}

/** Parses the service's JSON; kept apart from the client so it is testable on its own. */
object RunnersJson {
    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it) }

    /** The release tag as people read it: pve-runners-v1.0.3 is "1.0.3"; older pve-runners-build-8 is "build-8". */
    fun version(tag: String): String = tag.removePrefix("pve-runners-v").removePrefix("pve-runners-")

    fun status(o: JSONObject): RunnersStatus {
        val rows = o.optJSONArray("runners")
        return RunnersStatus(
            version = version(o.optString("version")),
            host = o.optString("host"),
            max = o.optInt("max"),
            runners = if (rows == null) emptyList() else (0 until rows.length()).map {
                val r = rows.getJSONObject(it)
                RunnerRow(r.optInt("id"), r.optString("name"), r.optString("status"), r.optString("pool"),
                    r.optString("owner"), r.optString("age"), r.optJSONArray("tags").strings(), r.optDouble("cores", 0.0),
                    r.optLong("mem"), r.optLong("maxmem"))
            },
            pending = o.optJSONArray("pending").strings(),
            storage = o.optString("storage"),
            warnings = o.optJSONArray("warnings").strings(),
        )
    }

    private fun groups(a: JSONArray?): List<SettingsGroup> = if (a == null) emptyList() else (0 until a.length()).map { i ->
        val g = a.getJSONObject(i)
        val fields = g.optJSONArray("fields") ?: JSONArray()
        SettingsGroup(g.optString("id"), g.optString("title"), (0 until fields.length()).map { j ->
            val f = fields.getJSONObject(j)
            RunnerSetting(f.optString("name"), f.optString("label"), f.optString("help"), f.optString("kind"),
                f.optString("value"), f.optJSONArray("options").strings(), f.optBoolean("set"))
        })
    }

    fun settings(o: JSONObject) = RunnersSettings(
        hostId = o.optString("host_id"),
        sections = groups(o.optJSONArray("sections")),
        pools = groups(o.optJSONArray("pools")),
        targets = groups(o.optJSONArray("targets")),
    )

    fun action(o: JSONObject): RunnerAction {
        val last = o.optJSONObject("last")?.let {
            ActionRun(it.optBoolean("running"), it.optString("output"), it.optString("error"), it.optString("started"),
                it.optString("ended"))
        }
        return RunnerAction(o.optString("name"), o.optString("label"), o.optString("help"), o.optString("group"),
            o.optJSONArray("args").strings(), o.optString("confirm"), last)
    }
}
