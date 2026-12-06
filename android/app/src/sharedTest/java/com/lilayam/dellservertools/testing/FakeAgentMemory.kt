package com.lilayam.dellservertools.testing

import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * The memory store and usage numbers of the fake agent (API.md, "Memory" and `GET /api/v1/usage`), kept apart from
 * [FakeClaudeHost]. Validation follows the real agent: kebab-case names of at most 60 characters, a one-line
 * description of at most 240, the four types, 16 KiB bodies, 500 memories.
 */
class FakeAgentMemory {
    data class Entry(val name: String, val description: String, val type: String, val body: String, val updated: Long)

    val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    /** "METHOD path" of every memory call, in order, for tests asserting the exact requests. */
    val calls = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Volatile
    var clock = 1_700_000_000L

    /**
     * Set, every memory call waits for it to open before it is answered, so tests can play a request still in
     * flight (a slow PC) and what the app does meanwhile. Each call reads it once, when it arrives.
     */
    @Volatile
    var hold: java.util.concurrent.CountDownLatch? = null

    /** Set, [hold] applies only to calls with this method (e.g. "POST", past quick capture's list read). */
    @Volatile
    var holdOnly: String? = null

    fun seed(name: String, description: String, type: String = "user", body: String = "") {
        entries[name] = Entry(name, description, type, body, clock++)
    }

    private val nameRe = Regex("[a-z0-9]+(-[a-z0-9]+)*")

    private fun json(code: Int, body: JSONObject) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body.toString())

    private fun error(code: Int, token: String, msg: String) = json(code, JSONObject().put("error", msg).put("code", token))

    private fun view(e: Entry, full: Boolean) = JSONObject().put("name", e.name).put("description", e.description)
        .put("type", e.type).put("size", e.body.toByteArray().size).put("updated", e.updated)
        .apply { if (full) put("body", e.body) }

    /**
     * Every memory request arrives here first, outside FakeClaudeHost's lock (so a held call doesn't stop the others):
     * it is recorded in [calls] and waits for [hold].
     */
    fun arrive(method: String, path: String) {
        calls += "$method $path"
        hold?.takeIf { holdOnly == null || holdOnly == method }?.await(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    fun handle(method: String, path: String, req: JSONObject): MockResponse {
        val query = path.substringAfter('?', "")
        val name = query.split('&').firstOrNull { it.startsWith("name=") }?.removePrefix("name=")
            ?.let { URLDecoder.decode(it, "UTF-8") }
        return when (method) {
            "GET" -> if (name == null) {
                json(200, JSONObject().put("memories", JSONArray(entries.values.sortedBy { it.name }.map { view(it, false) })))
            } else {
                entries[name]?.let { json(200, JSONObject().put("memory", view(it, true))) }
                    ?: error(404, "unknown_memory", "unknown memory")
            }
            "POST", "PUT" -> write(method == "POST", req)
            "DELETE" -> if (name != null && entries.remove(name) != null) json(200, JSONObject().put("ok", true))
            else error(404, "unknown_memory", "unknown memory")
            else -> error(404, "not_found", "not found")
        }
    }

    private fun write(add: Boolean, req: JSONObject): MockResponse {
        val name = req.optString("name")
        val description = req.optString("description").trim().replace(Regex("\\s+"), " ")
        val type = req.optString("type")
        val body = req.optString("body")
        if (name.length > 60 || !nameRe.matches(name)) return error(400, "bad_request", "bad name")
        if (description.isEmpty() || description.length > 240) return error(400, "bad_request", "bad description")
        if (type !in setOf("user", "feedback", "project", "reference")) return error(400, "bad_request", "bad type")
        if (body.toByteArray().size > 16 * 1024) return error(413, "too_large", "too large")
        if (add) {
            if (entries.containsKey(name)) return error(409, "exists", "a memory with that name exists")
            if (entries.size >= 500) return error(409, "too_many", "too many memories")
        } else if (!entries.containsKey(name)) return error(404, "unknown_memory", "unknown memory")
        val e = Entry(name, description, type, body, clock++)
        entries[name] = e
        return json(if (add) 201 else 200, JSONObject().put("memory", view(e, true)))
    }

    /** What `GET /api/v1/usage` answers; tests replace it to play other situations. */
    @Volatile
    var usage: JSONObject = defaultUsage()

    fun usageResponse(): MockResponse = json(200, usage)

    companion object {
        /** An active 5-hour window 3h 20m from its reset, and a week of use spread over two folders. */
        fun defaultUsage(): JSONObject {
            val now = 1_700_046_657L
            fun tokens(i: Long, o: Long, r: Long, c: Long) =
                JSONObject().put("input", i).put("output", o).put("cacheRead", r).put("cacheCreation", c).put("total", i + o + r + c)
            fun share(folder: String, session: String?, seven: Long, five: Long) = JSONObject()
                .apply { if (session != null) put("session", session) else put("name", folder) }
                .apply { if (session != null) put("folder", folder) }
                .put("sevenDayTokens", seven).put("fiveHourTokens", five).put("lastAt", now - 600)
            return JSONObject().put("estimate", true).put("measured", true).put("partial", false)
                .put("fiveHour", JSONObject().put("tokens", tokens(120, 4_000, 900_000, 30_000))
                    .put("startedAt", now - 5 * 3600 + 12_000).put("resetsAt", now + 12_000).put("active", true))
                .put("sevenDay", JSONObject().put("tokens", tokens(500, 20_000, 3_000_000, 130_000))
                    .put("startedAt", now - 7 * 86_400).put("resetsAt", now + 2 * 86_400))
                .put("sessions", JSONArray(listOf(
                    share("myproject", "0123abcd-4567-89ef", 2_500_000, 934_120),
                    share("waiting-one", "fedc9876-5432-10ab", 650_500, 0),
                )))
                .put("folders", JSONArray(listOf(
                    share("myproject", null, 2_500_000, 934_120), share("waiting-one", null, 650_500, 0),
                )))
                .put("sampledAt", now)
        }
    }
}
