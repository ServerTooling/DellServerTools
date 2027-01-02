package com.lilayam.dellservertools.testing

import java.io.Closeable
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject

/**
 * A fake Benchyard Agent (linux-agent/rc-web/server.py) over real HTTP, speaking linux-agent/API.md: pairing with a
 * one-time code, HMAC-signed requests (checked here with its own code, not the app's signer), folders and actions.
 * It plays `tailscale serve` too, so it doesn't check Tailscale headers.
 */
class FakeClaudeHost(listenPort: Int = 0) : Closeable {
    val server = MockWebServer()
    val port: Int get() = server.port

    /** How often the folder list was read: the Control Deck polls it while shown. */
    val folderReads = java.util.concurrent.atomic.AtomicInteger()

    /** The code `benchyard-agent pair` would have printed; single use. */
    @Volatile
    var pairingCode: String? = "123456"

    /** Paired devices: name to secret (hex). */
    val devices = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** "folder action[ extra]" for each action the app ran, e.g. "myproject key y". */
    val actions = CopyOnWriteArrayList<String>()

    /** Requests refused for their signature, by code. */
    val refused = CopyOnWriteArrayList<String>()

    @Volatile
    var version = "1.0.0"

    @Volatile
    var updates = 0

    /**
     * Runs after an /info answer is built and before it is sent, outside the fake's lock: a test can hold one answer
     * back with it (a slow reply arriving after a newer one).
     */
    @Volatile
    var onInfo: (() -> Unit)? = null

    /** After an update, this many /info calls still answer as the old version (a slow restart). */
    @Volatile
    var staleInfoAfterUpdate = 0

    @Volatile
    private var oldVersion: String? = null

    /** False plays an agent older than 1.1.0, which has no /api/v1/stats. */
    @Volatile
    var hasStats = true

    /** True plays an agent 1.2.0+ with in-app chats (`features: ["chat"]`). */
    @Volatile
    var hasChat = false

    /** With [hasChat]: an agent 1.3.0+ whose chats take a permission mode (`features: [..., "permission_mode"]`). */
    var hasPermissionMode = true

    /** With [hasChat]: an agent 1.4.0+ with sessions next to Remote Control (`features: [..., "sessions"]`). */
    @Volatile
    var hasSessions = false

    /** With [hasSessions]: an agent 1.5.0+ that moves a session to Remote Control (`move_to_remote_control`). */
    @Volatile
    var hasMoveToRemoteControl = false
    var hasRenameSession = false

    /** `chat/send` bodies over this many bytes get the agent's 413; lower it to play an older agent (4096). */
    @Volatile
    var chatSendMaxBody = 12 * 100_000 + 16 * 1024

    /** With [hasChat]: an agent 1.6.3+ whose chats take emoji reactions (`reactions`, `chat/react`). */
    @Volatile
    var hasReactions = false

    /** `apiKeyPresent` in info: an Anthropic API key is set in the agent's environment. */
    @Volatile
    var apiKeyPresent = false

    /** An agent with `GET sessions/state` (feature `session_state`), answering [liveSessions]. */
    @Volatile
    var hasSessionState = false

    /** One entry of `GET sessions/state`. */
    data class Live(
        val sessionId: String,
        val folder: String?,
        val name: String,
        val state: String,
        val reason: String? = null,
        val question: String? = null,
        val waitingSince: Double? = null,
        /** The build it is about, when it is one. */
        val run: String? = null,
    )

    /** What `GET sessions/state` answers (needs-you first, as the agent sorts them). */
    val liveSessions = CopyOnWriteArrayList<Live>()

    /** When set, `sessions/state` answers this status and raw body instead (a failing or garbled check). */
    @Volatile
    var liveStateAnswer: Pair<Int, String>? = null

    /** How many times `sessions/state` was read. */
    @Volatile
    var liveReads = 0

    private fun liveJson() = JSONObject().put("sessions", JSONArray(liveSessions.map { l ->
        JSONObject().put("sessionId", l.sessionId).put("folder", l.folder ?: JSONObject.NULL).put("name", l.name)
            .put("state", l.state).put("reason", l.reason ?: JSONObject.NULL).put("question", l.question ?: JSONObject.NULL)
            .put("waitingSince", l.waitingSince ?: JSONObject.NULL).apply { l.run?.let { put("run", it) } }
    }))

    /** The memory store and usage numbers (see [FakeAgentMemory]). */
    val memory = FakeAgentMemory()

    /** True plays an agent with `memory` in its features. */
    @Volatile
    var hasMemory = false

    /** True plays an agent with `search` in its features; [searchResponder] makes the answer for each query. */
    @Volatile
    var hasSearch = false

    @Volatile
    var searchResponder: (String) -> JSONObject = { JSONObject().put("chats", JSONArray()).put("notes", JSONArray())
        .put("partial", false).put("reason", JSONObject.NULL).put("scannedFiles", 0) }
    val searchQueries = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** True plays an agent with `trust` in its features (`POST /api/v1/trust`); needs [hasChat]. */
    @Volatile
    var hasTrust = false

    /** False plays an agent that predates `GET /api/v1/usage` (404). */
    @Volatile
    var hasUsage = false

    /** The Home assistant (see [FakeAgentAssistant]); needs [hasChat] and [hasSessions] too. */
    val assistant = FakeAgentAssistant()

    /** Specs and runs (see [FakeAgentBuilds]). */
    val builds = FakeAgentBuilds()

    private data class Folder(
        var health: String,
        var autostart: Boolean,
        var screen: String,
        var sessionEnded: Boolean = false,
        var mode: String = "rc",
        var trusted: Boolean = true,
        var lastUsed: Long? = null,
    )

    /** An agent with `folder_prefs` (which folders are shown and pinned, kept on the PC), as linux-agent/API.md says. */
    @Volatile
    var hasFolderPrefs = false

    /** What the PC holds; changed only through `POST folder_prefs` (or [addFolder] and a create), like the real agent. */
    @Volatile
    var prefsConfigured = false
    val shown = CopyOnWriteArrayList<String>()
    val pinned = CopyOnWriteArrayList<String>()

    @Volatile
    var prefsRevision = 0L

    /** Every `POST folder_prefs` body, to assert what the app sent. */
    val prefsPosts = CopyOnWriteArrayList<JSONObject>()

    /** When set, `folder_prefs` answers this status (a failing PC). */
    @Volatile
    var prefsFailure: Int? = null

    /** An agent with `logs` (it sends its own log to Grafana Loki), as linux-agent/API.md says. */
    @Volatile
    var hasLogs = false

    /** What the PC holds for Loki (url, user, token); null = off. The token is never sent back. */
    @Volatile
    var logsConfig: Triple<String, String, String>? = null

    /** What the agent says its last push did; null = fine. */
    @Volatile
    var logsError: String? = null

    /** Every `POST logs` body, to assert what the app sent. */
    val logsPosts = CopyOnWriteArrayList<JSONObject>()

    /** Folders whose next `start` stops at Claude's one-time folder trust question, as a first Remote Control does. */
    val asksTrustOnStart: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Makes a folder exist on the PC, as if cloned there by hand: it starts hidden (not shown) like the real agent's. */
    fun addFolder(name: String, lastUsed: Long? = null, health: String = "down") {
        folders[name] = Folder(health, false, if (health == "ok") "Remote Control active: https://claude.ai/code/session_$name" else "", lastUsed = lastUsed)
    }

    /** [n] folders `proj-001`…, none used lately. */
    fun addFolders(n: Int) {
        for (i in 1..n) addFolder("proj-" + i.toString().padStart(3, '0'))
    }

    fun setLastUsed(name: String, epochSeconds: Long?) {
        folders.getValue(name).lastUsed = epochSeconds
    }

    fun setHealth(name: String, health: String) {
        folders.getValue(name).apply {
            this.health = health
            screen = when (health) {
                "ok" -> "Remote Control active: https://claude.ai/code/session_$name"
                "waiting" -> "Do you trust the files in this folder?\n 1. Yes\n 2. No\n(y/n)?"
                else -> ""
            }
        }
    }

    private fun prefsJson(): JSONObject {
        val live = folders.keys
        val sh = shown.filter { it in live }
        val pin = pinned.filter { it in live }
        return JSONObject().put("configured", prefsConfigured).put("shown", JSONArray(sh + pin.filter { it !in sh }))
            .put("pinned", JSONArray(pin)).put("revision", prefsRevision)
    }

    private fun prefsChange(req: JSONObject): MockResponse {
        fun names(key: String): List<String>? = req.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.optString(it) } }
        val init = req.optJSONObject("init")?.let { o -> o.optJSONArray("shown")?.let { a -> (0 until a.length()).map { a.optString(it) } } }
        val all = listOfNotNull(init, names("show"), names("hide"), names("pin"), names("unpin")).flatten()
        if (all.any { it !in folders }) return error(400, "unknown_folder", "unknown folder")
        prefsPosts += req
        if (init != null && !prefsConfigured) {
            init.forEach { if (it !in shown) shown += it }
            prefsConfigured = true
        }
        names("show")?.forEach { if (it !in shown) shown += it }
        names("hide")?.forEach { shown.remove(it); pinned.remove(it) }
        names("pin")?.forEach { if (it !in pinned) pinned += it; if (it !in shown) shown += it }
        names("unpin")?.forEach { pinned.remove(it) }
        prefsRevision++
        return json(200, prefsJson())
    }

    /** Marks a folder untrusted (Claude Code's trust dialog never accepted there). */
    fun untrust(name: String) {
        folders.getValue(name).trusted = false
    }

    fun mode(name: String): String = folders.getValue(name).mode

    /** Remote Control running and connected in the folder (as after Start). */
    fun startRemoteControl(name: String) {
        folders.getValue(name).apply {
            mode = "rc"
            health = "ok"
            screen = "Remote Control active: https://claude.ai/code/session_$name"
        }
    }

    val chat = FakeClaudeChats()

    /** Conversations a `claude` in a terminal on the PC has open: archiving leaves them running and says so. */
    val openInTerminal: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    /** Every `sessions/archive` request body that went through. */
    val archives = CopyOnWriteArrayList<String>()

    /** The folder's conversation was archived: Remote Control keeps running and offers its environment link. */
    fun endSession(name: String) {
        folders.getValue(name).sessionEnded = true
    }

    private val folders = linkedMapOf(
        "myproject" to Folder("down", false, ""),
        "waiting-one" to Folder("waiting", true, "Do you trust the files in this folder?\n 1. Yes\n 2. No\n(y/n)?"),
    )
    private val nonces = mutableSetOf<String>()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.substringBefore('?') == "/api/v1/memory") memory.arrive(request.method.orEmpty(), path)
                if (path.startsWith("/api/v1/chat/events?")) return waitForEvents(request)
                if (path == "/api/v1/folders" && request.method == "GET") folderReads.incrementAndGet()
                return handle(request).also { if (path == "/api/v1/info") onInfo?.invoke() }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), listenPort)
    }

    private fun json(code: Int, body: JSONObject) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body.toString())

    private fun error(code: Int, token: String, msg: String) = json(code, JSONObject().put("error", msg).put("code", token))

    @Synchronized
    private fun handle(r: RecordedRequest): MockResponse {
        val path = r.path.orEmpty()
        val body = r.body.clone().readByteArray()
        if (r.method != "GET" && r.getHeader("X-Requested-With") != "claude-rc-web") {
            return error(400, "missing_header", "missing header")
        }
        if (path == "/api/v1/pair" && r.method == "POST") return pair(JSONObject(String(body)))
        verify(r, path, body)?.let { (token, msg) ->
            refused += token
            return error(401, token, msg)
        }
        val req = if (body.isEmpty() || path.startsWith("/api/v1/upload")) JSONObject() else JSONObject(String(body))
        return when {
            path == "/api/v1/info" -> json(200, info().also { o ->
                oldVersion?.let { if (staleInfoAfterUpdate > 0) { staleInfoAfterUpdate--; o.put("agentVersion", it) } }
            })
            path == "/api/v1/folders" -> json(200, JSONObject().put("folders", JSONArray(folders.keys.map(::status)))
                .put("user", "Me").put("defaults", defaults()))
            path == "/api/v1/folder_prefs" && hasFolderPrefs -> prefsFailure?.let { error(it, "failed", "failed") }
                ?: if (r.method == "GET") json(200, prefsJson()) else prefsChange(req)
            path == "/api/v1/logs" && hasLogs -> {
                if (r.method == "POST") {
                    logsPosts.add(req)
                    logsConfig = if (req.optBoolean("clear")) null else Triple(req.getString("url"), req.optString("user"),
                        req.optString("token").ifBlank { logsConfig?.third.orEmpty() })
                }
                val c = logsConfig
                json(200, JSONObject().put("configured", c != null).put("url", c?.first.orEmpty()).put("user", c?.second.orEmpty())
                    .put("tokenSet", c != null).put("lastPush", if (c != null && logsError == null) 1765400000L else JSONObject.NULL)
                    .put("lastError", if (c != null) logsError ?: JSONObject.NULL else JSONObject.NULL).put("shipped", if (c != null) 12 else 0))
            }
            path == "/api/v1/action" && r.method == "POST" -> action(req)
            path == "/api/v1/create" && r.method == "POST" -> create(req)
            path == "/api/v1/trust" && r.method == "POST" && hasTrust -> {
                val name = req.optString("folder")
                val f = folders[name] ?: return error(400, "unknown_folder", "unknown folder")
                f.trusted = true
                actions += "$name trust"
                json(200, JSONObject().put("status", status(name)))
            }
            path == "/api/v1/update" && r.method == "GET" ->
                json(200, JSONObject().put("current", version).put("latest", "1.1.0").put("tag", "linux-agent-v1.1.0")
                    .put("available", version != "1.1.0"))
            path == "/api/v1/update" && r.method == "POST" -> {
                val from = version
                oldVersion = from
                version = "1.1.0"
                updates++
                json(200, JSONObject().put("from", from).put("to", version).put("updated", from != version)
                    .put("restarting", from != version).put("output", "Updated $from -> $version; the agent restarts in a few seconds."))
            }
            path.substringBefore('?') == "/api/v1/memory" && hasMemory -> memory.handle(r.method.orEmpty(), path, req)
            path == "/api/v1/assistant" && r.method == "GET" && assistant.enabled -> json(200, assistant.status())
            builds.handles(path) -> builds.handle(r.method.orEmpty(), path, query(path), req).let { (code, body) -> json(code, body) }
            path.startsWith("/api/v1/search?q=") && r.method == "GET" && hasSearch -> {
                val q = java.net.URLDecoder.decode(path.substringAfter("?q="), "UTF-8")
                searchQueries.add(q)
                json(200, searchResponder(q))
            }
            path == "/api/v1/usage" && r.method == "GET" && hasUsage -> memory.usageResponse()
            path == "/api/v1/stats" && r.method == "GET" && hasStats -> json(200, stats())
            path == "/api/v1/mode" && r.method == "POST" && hasChat -> setMode(req)
            path == "/api/v1/sessions/state" && r.method == "GET" && hasSessionState -> {
                liveReads++
                liveStateAnswer?.let { (code, body) ->
                    MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
                } ?: json(200, liveJson())
            }
            hasChat && (path.startsWith("/api/v1/chat") || path.startsWith("/api/v1/upload") ||
                path.startsWith("/api/v1/sessions") ||
                path.startsWith("/api/v1/file")) -> chatCall(r.method.orEmpty(), path, req, body, r.getHeader("Range"))
            else -> error(404, "not_found", "not found")
        }
    }

    /** Long poll: checked under the lock, waited outside it, so other calls (send, permission) go through meanwhile. */
    private fun waitForEvents(r: RecordedRequest): MockResponse {
        val q = query(r.path.orEmpty())
        val first = synchronized(this) {
            verify(r, r.path.orEmpty(), ByteArray(0))?.let { (token, msg) -> refused += token; return error(401, token, msg) }
            if (!hasChat) return error(404, "not_found", "not found")
            chat.page(q) ?: return error(404, "unknown_chat", "unknown chat")
        }
        if (first.optJSONArray("events")!!.length() > 0 || !chat.unchanged(q, first)) return json(200, first)
        // Tests keep the wait short; the app's own timeout logic is covered by the agent's tests.
        val until = System.currentTimeMillis() + minOf(q["wait"]?.toLongOrNull() ?: 0, maxWaitSeconds) * 1000
        while (System.currentTimeMillis() < until) {
            Thread.sleep(25)
            val page = synchronized(this) { chat.page(q)!! }
            if (page.optJSONArray("events")!!.length() > 0 || !chat.unchanged(q, page)) return json(200, page)
        }
        return json(200, synchronized(this) { chat.page(q)!! })
    }

    /** The longest a long poll waits here, whatever the app asks for. */
    @Volatile
    var maxWaitSeconds = 2L

    private fun setMode(req: JSONObject): MockResponse {
        val name = req.optString("folder")
        val f = folders[name] ?: return error(400, "unknown_folder", "unknown folder")
        when (req.optString("mode")) {
            "app" -> {
                if (!f.trusted) return error(409, "not_trusted", "Open Claude Code in this folder once and trust it first.")
                f.mode = "app"
                f.health = "down"
                f.screen = ""
            }
            "rc" -> {
                f.mode = "rc"
                chat.stopFolder(name)
                f.health = "ok"
                f.screen = "Remote Control active: https://claude.ai/code/session_$name"
            }
            else -> return error(400, "bad_request", "mode must be rc or app")
        }
        actions += "$name mode ${f.mode}"
        return json(200, JSONObject().put("code", 0).put("output", "mode ${f.mode}").put("status", status(name)))
    }

    /** Every `chat/start` a 1.4.0+ agent got, as its JSON body. */
    val starts = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Bodies of `sessions/remote_control` requests. */
    val moves = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** `chat/start` of an agent 1.4.0+: chats run next to Remote Control (API.md). */
    private fun startSession(req: JSONObject): MockResponse {
        starts += req.toString()
        val name = req.optString("folder")
        if (assistant.enabled && name in assistant.folders) {
            assistant.error?.let { return error(409, "assistant_unavailable", it) }
            val c = if (req.has("chat")) chat.openChat(name, req.optString("chat"))
            else chat.start(name, req.optBoolean("new") || name == ".quick")
            return json(200, JSONObject().put("chat", c))
        }
        val f = folders[name] ?: return error(400, "unknown_folder", "unknown folder")
        if (!f.trusted) return error(409, "not_trusted", "Claude hasn't been trusted in this folder yet.")
        val rcRunning = f.mode == "rc" && f.health != "down"
        var session = req.optString("session").ifBlank { null }
        val c = when {
            req.optBoolean("takeOver") -> {
                f.health = "down"
                f.screen = ""
                chat.rcStopped(name)
                actions += "$name stop"
                session = session ?: chat.newestConversation(name)
                if (session != null) chat.openSession(name, session) else chat.start(name, true)
            }
            req.has("chat") -> {
                if (rcRunning && chat.rcSession(name) != null && chat.rcSession(name) == chat.sessionOfOrNull(req.optString("chat"))) {
                    return error(409, "remote_control_session", "Remote Control is using this conversation.")
                }
                chat.openChat(name, req.optString("chat"))
            }
            session != null -> {
                if (rcRunning && session == chat.rcSession(name)) {
                    return error(409, "remote_control_session", "Remote Control is using this conversation.")
                }
                if (rcRunning && session == chat.newestConversation(name) && !chat.isHeld(name, session)) {
                    return error(409, "remote_control_session",
                        "Remote Control is using this conversation. Move it into the app, or open another one.")
                }
                chat.openSession(name, session)
            }
            else -> chat.start(name, req.optBoolean("new"))
        }
        return json(200, JSONObject().put("chat", c))
    }

    private fun chatCall(method: String, path: String, req: JSONObject, body: ByteArray, range: String?): MockResponse {
        val route = path.substringBefore('?')
        val q = query(path)
        return try {
            when {
                route == "/api/v1/chats" && method == "GET" ->
                    json(200, JSONObject().put("chats", JSONArray(chat.list(q["folder"]))))
                route == "/api/v1/sessions" && method == "GET" && hasSessions -> {
                    if (folders[q["folder"]] == null && !(assistant.enabled && q["folder"] in assistant.folders)) return error(400, "unknown_folder", "unknown folder")
                    json(200, JSONObject().put("sessions", JSONArray(chat.sessions(q["folder"]!!, q["archived"] == "1"))))
                }
                route == "/api/v1/sessions/archive" && method == "POST" && hasSessions -> {
                    val name = req.optString("folder")
                    val session = req.optString("session")
                    val on = req.optBoolean("archived", true)
                    val f = folders[name]
                    // As the agent decides: the conversation Remote Control was moved to, else the newest no chat has.
                    val rcHasIt = on && f != null && f.mode == "rc" && f.health != "down" &&
                        (session == chat.rcSession(name) ||
                            (chat.rcSession(name) == null && session == chat.newestConversation(name) && !chat.isHeld(name, session)))
                    if (rcHasIt && !req.optBoolean("stopRemoteControl")) {
                        return error(409, "remote_control_session",
                            "Remote Control is running this conversation. Archiving it stops Remote Control in this folder.")
                    }
                    chat.archive(name, session, on)
                    archives += req.toString()
                    val out = JSONObject().put("ok", true).put("archived", on)
                    if (rcHasIt) {
                        f!!.health = "down"
                        f.screen = ""
                        chat.rcStopped(name)
                        actions += "$name stop"
                        out.put("stoppedRemoteControl", true)
                    } else if (on && session in openInTerminal) {
                        out.put("openInTerminal", true)
                    }
                    json(200, out)
                }
                route == "/api/v1/chat/start" && method == "POST" && hasSessions -> startSession(req)
                route == "/api/v1/sessions/rename" && method == "POST" && hasRenameSession -> {
                    if (req.optString("folder") !in folders) return error(400, "unknown_folder", "unknown folder")
                    val t = chat.rename(req.optString("folder"), req.optString("session"), req.opt("title") as? String)
                    json(200, JSONObject().put("ok", true).put("title", t))
                }
                route == "/api/v1/sessions/remote_control" && method == "POST" && hasMoveToRemoteControl -> {
                    moves += req.toString()
                    val name = req.optString("folder")
                    if (name !in folders) return error(400, "unknown_folder", "unknown folder")
                    chat.moveToRemoteControl(name, req.optString("session"))
                    actions += "$name stop"
                    actions += "$name start ${req.optString("session")}"
                    startRemoteControl(name)
                    json(200, JSONObject().put("code", 0).put("output", "claude-rc: did start").put("status", status(name)))
                }
                route == "/api/v1/chat/start" && method == "POST" -> {
                    val folder = req.optString("folder")
                    val f = folders[folder] ?: return error(400, "unknown_folder", "unknown folder")
                    if (f.mode != "app") return error(409, "not_in_app", "This folder runs Remote Control.")
                    json(200, JSONObject().put("chat", chat.start(folder, req.optBoolean("new"))))
                }
                route == "/api/v1/chat/send" && method == "POST" ->
                    if (body.size > chatSendMaxBody) error(413, "too_large", "request too large") else json(200, chat.send(req))
                route == "/api/v1/chat/interrupt" && method == "POST" -> { chat.interrupt(req.optString("chat")); ok() }
                route == "/api/v1/chat/stop" && method == "POST" -> { chat.stop(req.optString("chat")); ok() }
                route == "/api/v1/chat/delete" && method == "POST" -> { chat.delete(req.optString("chat")); ok() }
                route == "/api/v1/chat/permission_mode" && method == "POST" && hasPermissionMode -> {
                    chat.setMode(req.optString("chat"), req.optString("mode"))
                    json(200, JSONObject().put("ok", true).put("mode", req.optString("mode")))
                }
                route == "/api/v1/chat/react" && method == "POST" && hasReactions -> json(200, chat.react(req))
                route == "/api/v1/chat/permission" && method == "POST" -> {
                    chat.answer(req.optString("chat"), req.optString("id"), req.optBoolean("allow"))
                    ok()
                }
                route == "/api/v1/upload" && method == "POST" -> json(200, chat.upload(q, body))
                route == "/api/v1/file" && method == "GET" -> chat.download(q["chat"].orEmpty(), q["file"].orEmpty(), range)
                else -> error(404, "not_found", "not found")
            }
        } catch (e: FakeClaudeChats.Refused) {
            json(e.status, JSONObject().put("error", e.message).put("code", e.code).apply { e.received?.let { put("received", it) } })
        }
    }

    private fun ok() = json(200, JSONObject().put("ok", true))

    private fun query(path: String): Map<String, String> = path.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
        .associate { kv -> kv.substringBefore('=') to java.net.URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8") }

    private fun verify(r: RecordedRequest, path: String, body: ByteArray): Pair<String, String>? {
        val device = r.getHeader("X-CC-Device")
        val ts = r.getHeader("X-CC-Timestamp")
        val nonce = r.getHeader("X-CC-Nonce")
        val sig = r.getHeader("X-CC-Signature")
        if (device == null || ts == null || nonce == null || sig == null) return "unsigned" to "unsigned"
        val secret = devices[device] ?: return "unknown_device" to "not paired"
        val t = ts.toLongOrNull() ?: return "skew" to "bad timestamp"
        if (kotlin.math.abs(System.currentTimeMillis() / 1000 - t) > 60) return "skew" to "clock skew"
        val bodyHash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        val message = "${r.method}\n$path\n$ts\n$nonce\n$bodyHash"
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(secret.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), "HmacSHA256"))
        }
        val want = mac.doFinal(message.toByteArray()).joinToString("") { "%02x".format(it) }
        if (!MessageDigest.isEqual(want.toByteArray(), sig.toByteArray())) return "bad_signature" to "bad signature"
        if (!nonces.add("$device/$nonce")) return "replay" to "replayed"
        return null
    }

    private fun pair(req: JSONObject): MockResponse {
        val name = req.optString("deviceName")
        val secret = req.optString("secret")
        if (!Regex("[A-Za-z0-9][A-Za-z0-9 ._-]{0,63}").matches(name)) return error(400, "bad_name", "bad deviceName")
        if (!Regex("[0-9a-f]{64}").matches(secret)) return error(400, "bad_secret", "bad secret")
        val code = pairingCode
        if (code == null || req.optString("code") != code) {
            return error(403, "bad_code", "Wrong or expired code. Run `benchyard-agent pair` on the PC for a new one.")
        }
        pairingCode = null
        devices[name] = secret
        return json(200, info().put("device", name))
    }

    private fun defaults() = JSONObject().put("model", "claude-sonnet-5-5").put("effort", "high")

    /** 16 cores, 32 GiB with 24 GiB available, 1 TiB disk; every online folder uses 2 GiB, up 2h 5m. */
    private fun stats(): JSONObject {
        val gib = 1L shl 30
        val host = JSONObject().put("cpuPercent", 12.5).put("cores", 16).put("load", JSONArray(listOf(0.52, 0.4, 0.31)))
            .put("memTotalBytes", 32 * gib).put("memAvailableBytes", 24 * gib)
            .put("swapTotalBytes", 8 * gib).put("swapFreeBytes", 8 * gib)
            .put("diskPath", "~/repos").put("diskTotalBytes", 1024 * gib).put("diskFreeBytes", 768 * gib)
            .put("uptimeSeconds", 90_061).put("bootTime", 1_700_000_000L)
        val sessions = folders.filterValues { it.health != "down" }.keys.map { name ->
            JSONObject().put("name", name).put("cpuPercent", 0.3).put("memoryBytes", 2 * gib).put("cacheBytes", gib)
                .put("processes", 42).put("startedAt", 1_700_082_561L).put("ageSeconds", 7_500)
        }
        // myproject has six 1.5 GiB Claude worktrees (enough to suggest a cleanup), one of them stale.
        val trees = (1..6).map { i ->
            JSONObject().put("path", ".claude/worktrees/agent-$i").put("branch", "fix-$i")
                .put("sizeBytes", if (i == 6) 0 else 3 * gib / 2).put("prunable", i == 6)
        }
        val disk = JSONArray(listOf(
            JSONObject().put("name", "myproject").put("sizeBytes", 10 * gib).put("worktreesBytes", 15 * gib / 2)
                .put("worktrees", JSONArray(trees)).put("measuredAt", 1_700_090_000L),
            JSONObject().put("name", "waiting-one").put("sizeBytes", 512L shl 20).put("worktreesBytes", 0)
                .put("worktrees", JSONArray()).put("measuredAt", 1_700_090_000L),
        ))
        return JSONObject().put("host", host).put("sessions", JSONArray(sessions)).put("folders", disk)
            .put("sampledAt", 1_700_090_061L)
    }

    private fun info() = JSONObject().put("agentVersion", version).put("apiVersion", 1).put("hostname", "mypc")
        .put("defaults", defaults()).put("user", "Me").put("apiKeyPresent", apiKeyPresent).apply {
            if (hasSessionState && !hasChat) put("features", JSONArray(listOf("session_state")))
            if (hasChat) {
                put("features", JSONArray(listOfNotNull("chat", "permission_mode".takeIf { hasPermissionMode },
                    "sessions".takeIf { hasSessions }, "move_to_remote_control".takeIf { hasMoveToRemoteControl },
                    "rename_session".takeIf { hasRenameSession },
                    "reactions".takeIf { hasReactions }, "session_state".takeIf { hasSessionState })))
                put("capabilities", JSONObject().put("ffmpeg", false).put("whisper", false))
            }
            if (hasMemory) {
                val features = optJSONArray("features") ?: JSONArray().also { put("features", it) }
                features.put("memory")
            }
            if (assistant.enabled) {
                val features = optJSONArray("features") ?: JSONArray().also { put("features", it) }
                features.put("assistant").put("quick_question")
            }
            if (builds.enabled) {
                val features = optJSONArray("features") ?: JSONArray().also { put("features", it) }
                features.put("runs")
            }
            if (hasSearch) {
                val features = optJSONArray("features") ?: JSONArray().also { put("features", it) }
                features.put("search")
            }
            if (hasFolderPrefs) {
                val features = optJSONArray("features") ?: JSONArray().also { put("features", it) }
                features.put("folder_prefs")
            }
            if (hasLogs) {
                val features = optJSONArray("features") ?: JSONArray().also { put("features", it) }
                features.put("logs")
            }
            if (hasTrust && hasChat) optJSONArray("features")?.put("trust")
        }

    private fun status(name: String): JSONObject {
        val f = folders.getValue(name)
        val detail = when {
            f.mode == "app" -> "In-app · ~/repos/$name"
            f.health == "ok" -> "Connected · ~/repos/$name"
            f.health == "waiting" -> "Waiting for an answer · ~/repos/$name"
            else -> "Not running · ~/repos/$name"
        }
        return JSONObject().put("name", name).put("path", "/home/me/repos/$name").put("health", f.health)
            .put("detail", detail).put("autostart", f.autostart)
            .put("link", when {
                f.health != "ok" -> JSONObject.NULL
                f.sessionEnded -> "https://claude.ai/code?environment=env_$name"
                else -> "https://claude.ai/code/session_$name"
            })
            .put("screen", f.screen)
            .apply { f.lastUsed?.let { put("lastUsed", it) } ?: put("lastUsed", JSONObject.NULL) }
            .apply { if (hasChat) put("mode", f.mode).put("trusted", f.trusted) }
    }

    private fun action(req: JSONObject): MockResponse {
        val name = req.optString("folder")
        val f = folders[name] ?: return error(400, "unknown_folder", "unknown folder")
        val action = req.optString("action")
        var output = "claude-rc: did $action"
        when (action) {
            "start", "restart" -> if (asksTrustOnStart.remove(name)) {
                f.health = "waiting"
                f.trusted = false
                f.screen = "Remote Control starts Claude Code sessions in this folder.\nQuick safety check: is this a project you " +
                    "created or one you trust?\nTrust /home/me/repos/$name? [y/N]"
                output = "claude-rc: started Remote Control in the background.\nclaude-rc: it's waiting for a one-time answer."
            } else {
                f.health = "ok"
                f.screen = "Remote Control active: https://claude.ai/code/session_$name"
            }
            "stop" -> {
                f.health = "down"
                f.screen = ""
                chat.rcStopped(name)
            }
            "log" -> output = "line one\nline two"
            "autostart" -> {
                if (!req.has("on") || req.get("on") !is Boolean) return error(400, "bad_request", "on must be true or false")
                f.autostart = req.getBoolean("on")
            }
            "key" -> {
                val key = req.optString("key")
                if (key !in setOf("y", "n", "1", "2", "enter")) return error(400, "key_not_allowed", "key not allowed")
                output = "sent $key"
                if (key == "y") f.trusted = true
                f.health = "ok"
                f.screen = "Remote Control active"
            }
            else -> return error(400, "unknown_action", "unknown action")
        }
        actions += listOfNotNull(name, action, req.opt("key")?.toString(), req.opt("on")?.toString()).joinToString(" ")
        return json(200, JSONObject().put("code", 0).put("output", output).put("status", status(name)))
    }

    private fun create(req: JSONObject): MockResponse {
        val name = when (req.optString("kind")) {
            "clone" -> Regex("([A-Za-z0-9-]+)/([A-Za-z0-9._-]+)").matchEntire(req.optString("repo"))?.groupValues?.get(2)
                ?: return error(400, "bad_repo", "Use owner/repo, https://github.com/owner/repo or git@github.com:owner/repo")
            "new" -> req.optString("name").takeIf { Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,99}").matches(it) }
                ?: return error(400, "bad_name", "bad folder name")
            else -> return error(400, "bad_request", "unknown kind")
        }
        if (name in folders) return error(409, "exists", "$name already exists in /home/me/repos")
        folders[name] = Folder("down", false, "")
        if (hasFolderPrefs && name !in shown) shown += name  // a folder made from the app starts shown
        actions += "$name create ${req.optString("kind")}"
        return json(200, JSONObject().put("output", "Created /home/me/repos/$name").put("status", status(name)))
    }

    override fun close() = server.shutdown()
}
