package com.lilayam.dellservertools.core.claude

import com.lilayam.dellservertools.core.NetRetry
import com.lilayam.dellservertools.core.formatHostForUrl
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/** An error answer from the agent; [code] is API.md's stable token (`unknown_device`, `bad_code`, …). */
class ClaudeApiException(
    val httpStatus: Int,
    val code: String,
    message: String,
    /** For an upload chunk at the wrong offset (`wrong_offset`): the bytes the PC already has; else -1. */
    val received: Long = -1,
) : IOException(message) {
    /** What to tell the user: a plainer message for the codes that need one, else the agent's own. */
    fun userMessage(): String = when {
        code == "runner_outdated" -> RUNNER_OUTDATED
        // An agent from before runner_outdated passed its runner's bare "unknown op" on.
        message == "unknown op" -> "This chat is still on older code on the PC. Reopen it to update it."
        else -> message ?: "Error $httpStatus"
    }

    companion object {
        const val RUNNER_OUTDATED =
            "This chat is still on older code and will update when Claude finishes the current task."
    }
}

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
    /** Remote Control (the Claude apps) or in-app chats (agent 1.2.0+; older agents: always Remote Control). */
    val mode: ClaudeMode = ClaudeMode.REMOTE_CONTROL,
    /** Claude's folder trust was accepted here; in-app mode needs it. */
    val trusted: Boolean = false,
    /** Epoch seconds of the newest write to one of its conversations (`lastUsed`); null when none, or an older agent. */
    val lastUsed: Long? = null,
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
    /** Optional API parts (`chat` from agent 1.2.0). */
    val features: Set<String> = emptySet(),
    /** The PC adds frames/16 kHz audio (ffmpeg) and a transcript (whisper) to audio and video attachments. */
    val ffmpeg: Boolean = false,
    val whisper: Boolean = false,
    /** An Anthropic API key is set in the agent's environment (never used: claude starts without it); warn about it. */
    val apiKeyPresent: Boolean = false,
) {
    val hasChat: Boolean get() = "chat" in features

    /** In-app chats take a permission mode (agent 1.3.0+). */
    val hasPermissionMode: Boolean get() = "permission_mode" in features

    /** Several in-app sessions per folder next to Remote Control, the sessions list and archive (agent 1.4.0+). */
    val hasSessions: Boolean get() = "sessions" in features

    /** A session can be moved to Remote Control (agent 1.5.0+, `sessions/remote_control`). */
    val hasMoveToRemoteControl: Boolean get() = "move_to_remote_control" in features
    val hasRenameSession: Boolean get() = "rename_session" in features

    /** Claude's messages take emoji reactions (agent 1.6.3+, `chat/react`). */
    val hasReactions: Boolean get() = "reactions" in features

    /** `GET sessions/state`: which live sessions need you (feature `session_state`). */
    val hasSessionState: Boolean get() = "session_state" in features

    /** The agent keeps long-term memory files (`memory`, `/api/v1/memory`). */
    val hasMemory: Boolean get() = "memory" in features

    /** The Home assistant chat and its connections (`assistant`), and one-off questions (`quick_question`). */
    val hasAssistant: Boolean get() = "assistant" in features
    val hasQuickQuestion: Boolean get() = "quick_question" in features

    /** Specs to approve and the builds started from them (`runs`). */
    val hasRuns: Boolean get() = "runs" in features

    /** Which folders are shown and pinned, kept on the PC (`folder_prefs`); without it every folder is shown. */
    val hasFolderPrefs: Boolean get() = "folder_prefs" in features

    /** `GET search`: literal text search over conversations and memory notes (feature `search`). */
    val hasSearch: Boolean get() = "search" in features

    /** The agent can send its own log to Grafana Loki (`GET`/`POST /api/v1/logs`). */
    val hasLogs: Boolean get() = "logs" in features

    /** The app can answer Claude's folder trust question itself (`POST /api/v1/trust`), so a chat can start in a new folder. */
    val hasTrust: Boolean get() = "trust" in features
}

data class ClaudeFolders(val folders: List<ClaudeFolder>, val defaults: ClaudeDefaults, val user: String?)

/** The result of an action: the agent's exit [code] (2 from start = waiting for an answer) and output. */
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
 * The Benchyard Agent's v1 API on a Linux PC (linux-agent/API.md), reached over Tailscale.
 * Every call is signed with the secret this phone handed over when it paired.
 */
class ClaudeHostClient(
    host: String,
    port: Int,
    private val deviceName: String,
    private val secretHex: String,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    /** The app's version (BuildConfig.VERSION_NAME), sent as `X-App-Version` so the agent logs which build calls. */
    private val appVersion: String? = null,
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

    /** Which folders are shown and pinned; only when [ClaudeHostInfo.hasFolderPrefs]. */
    fun folderPrefs(): FolderPrefs = FolderPrefsJson.prefs(JSONObject(request("GET", "/api/v1/folder_prefs")))

    /** Applies [change] on the PC (under its lock, so another device's change is never lost) and returns the result. */
    fun changeFolderPrefs(change: FolderPrefsChange): FolderPrefs =
        FolderPrefsJson.prefs(JSONObject(request("POST", "/api/v1/folder_prefs", FolderPrefsJson.change(change))))

    /** Whether and how the agent sends its log to Loki. Only when the agent's features hold `logs`. */
    fun logs(): AgentLogs = AgentLogsJson.parse(JSONObject(request("GET", "/api/v1/logs")))

    /** Sets up (or, with null, turns off) the agent's log shipping; the agent sends at once and answers how it went. */
    fun setLogs(s: com.lilayam.dellservertools.core.logs.LokiSettings?): AgentLogs {
        val body = if (s == null) JSONObject().put("clear", true) else JSONObject().put("url", s.url).put("user", s.user).put("token", s.token)
        return AgentLogsJson.parse(JSONObject(request("POST", "/api/v1/logs", body)))
    }

    fun checkUpdate(): ClaudeUpdateCheck = ClaudeHostJson.updateCheck(JSONObject(request("GET", "/api/v1/update")))

    /** Host health and what each session uses; null from an agent older than 1.1.0, which has no stats. */
    fun stats(): ClaudeStats? = try {
        ClaudeStatsJson.stats(JSONObject(request("GET", "/api/v1/stats")))
    } catch (e: ClaudeApiException) {
        if (e.httpStatus == 404) null else throw e
    }

    /** Which live Claude Code sessions on the PC need you; only when [ClaudeHostInfo.hasSessionState]. */
    fun sessionsState(): List<LiveSession> = LiveSessionJson.list(JSONObject(request("GET", "/api/v1/sessions/state")))

    fun update(): ClaudeUpdateResult = ClaudeHostJson.updateResult(JSONObject(request("POST", "/api/v1/update", JSONObject())))

    // ------------------------------------------------------------------ memory and usage (API.md)

    /** Claude use in the 5-hour and 7-day windows; null from an agent that has no `/api/v1/usage` (404). */
    fun usage(): ClaudeUsage? = try {
        ClaudeUsageJson.usage(JSONObject(request("GET", "/api/v1/usage")))
    } catch (e: ClaudeApiException) {
        if (e.httpStatus == 404) null else throw e
    }

    /** Every memory, by name; without bodies. Only when the agent's features hold `memory`. */
    fun memories(): List<ClaudeMemory> = ClaudeMemoryJson.list(JSONObject(request("GET", "/api/v1/memory")))

    /** One memory with its body; `unknown_memory` (404) when it is gone. */
    fun memory(name: String): ClaudeMemory =
        ClaudeMemoryJson.memory(JSONObject(request("GET", "/api/v1/memory?name=${enc(name)}")).getJSONObject("memory"))

    /** Adds a memory; `exists` (409) when the name is taken. */
    fun addMemory(d: MemoryDraft): ClaudeMemory =
        ClaudeMemoryJson.memory(JSONObject(request("POST", "/api/v1/memory", ClaudeMemoryJson.draft(d))).getJSONObject("memory"))

    /** Replaces an existing memory wholesale; `unknown_memory` (404) when it is gone. */
    fun replaceMemory(d: MemoryDraft): ClaudeMemory =
        ClaudeMemoryJson.memory(JSONObject(request("PUT", "/api/v1/memory", ClaudeMemoryJson.draft(d))).getJSONObject("memory"))

    fun deleteMemory(name: String) {
        request("DELETE", "/api/v1/memory?name=${enc(name)}")
    }

    /** Whether Home can be opened, and how its connections did; only when [ClaudeHostInfo.hasAssistant]. */
    fun assistant(): AssistantStatus = AssistantJson.status(JSONObject(request("GET", "/api/v1/assistant")))

    // ------------------------------------------------------------------ specs and runs (only when ClaudeHostInfo.hasRuns)

    fun specs(): List<ClaudeSpec> = ClaudeBuildsJson.specs(JSONObject(request("GET", "/api/v1/specs")))

    /** One spec with its text. */
    fun spec(folder: String, spec: String): ClaudeSpec =
        ClaudeBuildsJson.spec(JSONObject(request("GET", "/api/v1/specs?folder=${enc(folder)}&spec=${enc(spec)}")).getJSONObject("spec"))

    /** Approves the text [s] holds, by its hash; `spec_changed` (409) when the file says something else by now. */
    fun approveSpec(s: ClaudeSpec): ClaudeSpec =
        ClaudeBuildsJson.spec(JSONObject(request("POST", "/api/v1/specs/approve",
            JSONObject().put("folder", s.folder).put("spec", s.spec).put("hash", s.hash))).getJSONObject("spec"))

    /** Builds an approved spec; only ever from the user's tap. */
    fun startRun(folder: String, spec: String): ClaudeRun =
        ClaudeBuildsJson.run(JSONObject(request("POST", "/api/v1/runs", JSONObject().put("folder", folder).put("spec", spec))).getJSONObject("run"))

    fun runs(): List<ClaudeRun> = ClaudeBuildsJson.runs(JSONObject(request("GET", "/api/v1/runs")))

    fun run(id: String, after: Long): RunPage = ClaudeBuildsJson.page(JSONObject(request("GET", "/api/v1/runs/${enc(id)}?after=$after")))

    fun stopRun(id: String): ClaudeRun = runAction(id, "stop", JSONObject())

    fun dismissRun(id: String): ClaudeRun = runAction(id, "dismiss", JSONObject())

    /** Pushes a done build's branch on the user's tap ("Push again", or "Push" with the switch off). */
    fun pushRun(id: String): ClaudeRun = runAction(id, "push", JSONObject())

    /** A project's "Push finished builds" switch; what it is now. */
    fun setPushSetting(folder: String, push: Boolean): Boolean =
        JSONObject(request("POST", "/api/v1/specs/settings", JSONObject().put("folder", folder).put("push", push)))
            .getJSONObject("settings").getBoolean("push")

    fun answerRun(id: String, ask: String, allow: Boolean): ClaudeRun =
        runAction(id, "permission", JSONObject().put("id", ask).put("allow", allow))

    fun setRunMode(id: String, mode: PermissionMode) {
        request("POST", "/api/v1/runs/${enc(id)}/permission_mode", JSONObject().put("mode", mode.wire))
    }

    private fun runAction(id: String, action: String, body: JSONObject): ClaudeRun =
        ClaudeBuildsJson.run(JSONObject(request("POST", "/api/v1/runs/${enc(id)}/$action", body)).getJSONObject("run"))

    /** Searches conversations and notes for [q] (feature `search`); [q] goes through [SearchRules.clean] first. */
    fun search(q: String): SearchResults =
        ClaudeSearchJson.results(JSONObject(request("GET", "/api/v1/search?q=${enc(q)}")))

    // ------------------------------------------------------------------ in-app chats (API.md, agent 1.2.0+)

    /** Switches a folder between Remote Control and in-app chats (never both). */
    /** The user's yes to Claude's folder trust question for [folder], asked in the app. Only after their tap. */
    fun trust(folder: String): ClaudeActionResult =
        ClaudeHostJson.trusted(JSONObject(request("POST", "/api/v1/trust", JSONObject().put("folder", folder))))

    fun setMode(folder: String, mode: ClaudeMode): ClaudeActionResult =
        ClaudeHostJson.action(JSONObject(request("POST", "/api/v1/mode",
            JSONObject().put("folder", folder).put("mode", mode.wire))))

    fun chats(folder: String? = null): List<ClaudeChatInfo> =
        ClaudeChatJson.chats(JSONObject(request("GET", "/api/v1/chats" + (folder?.let { "?folder=${enc(it)}" } ?: ""))))

    /** The folder's newest chat, or a new conversation with [new]; its runner is started on the PC. */
    fun startChat(folder: String, new: Boolean = false): ClaudeChatInfo =
        startChat(folder, if (new) ChatTarget.New else ChatTarget.Last)

    /** Opens [target] in the folder (agent 1.4.0+ for anything but [ChatTarget.Last] and [ChatTarget.New]). */
    fun startChat(folder: String, target: ChatTarget): ClaudeChatInfo {
        val body = JSONObject().put("folder", folder)
        when (target) {
            ChatTarget.Last -> {}
            ChatTarget.New -> body.put("new", true)
            is ChatTarget.Chat -> body.put("chat", target.id)
            is ChatTarget.Session -> body.put("session", target.session)
            is ChatTarget.TakeOver -> {
                body.put("takeOver", true)
                target.session?.let { body.put("session", it) }
            }
        }
        return ClaudeChatJson.chat(JSONObject(request("POST", "/api/v1/chat/start", body)).getJSONObject("chat"))
    }

    /** Every Claude conversation in the folder, newest first ([archived]: only the archived ones). */
    fun sessions(folder: String, archived: Boolean = false): List<ClaudeSession> =
        ClaudeChatJson.sessions(JSONObject(request("GET",
            "/api/v1/sessions?folder=${enc(folder)}" + if (archived) "&archived=1" else "")))

    /** Hides a conversation from [sessions] (nothing is deleted), or brings it back. */
    /** Remote Control continues [session] (its in-app chat lets go of it); agent 1.5.0+. */
    fun moveToRemoteControl(folder: String, session: String): ClaudeActionResult =
        ClaudeHostJson.action(JSONObject(request("POST", "/api/v1/sessions/remote_control",
            JSONObject().put("folder", folder).put("session", session))))

    /** Names a conversation (agent 1.6.0+); returns the name as the agent stored it (whitespace folded). */
    fun renameSession(folder: String, session: String, title: String): String =
        JSONObject(request("POST", "/api/v1/sessions/rename",
            JSONObject().put("folder", folder).put("session", session).put("title", title))).optString("title", title)

    /**
     * Archives (or unarchives) a conversation, which also stops what runs it on the PC. Remote Control running it is
     * stopped only with [stopRemoteControl] (it ends Remote Control for the folder): without it the agent answers 409
     * `remote_control_session` ([SessionArchive.needsRemoteControlStop]) so the app can ask first.
     */
    fun archiveSession(folder: String, session: String, archived: Boolean, stopRemoteControl: Boolean = false): ArchiveResult {
        val body = JSONObject().put("folder", folder).put("session", session).put("archived", archived)
        if (stopRemoteControl) body.put("stopRemoteControl", true)
        val o = JSONObject(request("POST", "/api/v1/sessions/archive", body))
        return ArchiveResult(o.optBoolean("stoppedRemoteControl"), o.optBoolean("openInTerminal"))
    }

    /** Sends a message; [id] is made once per message, so a retry after a lost answer never doubles it. */
    fun sendMessage(chat: String, id: String, text: String, voice: Boolean, files: List<String> = emptyList()): Boolean {
        val body = JSONObject().put("chat", chat).put("id", id).put("text", text).put("voice", voice)
            .put("files", JSONArray(files))
        return JSONObject(request("POST", "/api/v1/chat/send", body)).optBoolean("duplicate")
    }

    /**
     * Events after [after]; with nothing new the PC waits up to [waitSeconds] for one, or for the reply being typed
     * to change from [seen].
     */
    fun events(chat: String, after: Long, waitSeconds: Int, seen: ChatPartial? = null): ChatEventsPage {
        var path = "/api/v1/chat/events?chat=${enc(chat)}&after=$after&wait=$waitSeconds"
        if (seen != null) path += "&pn=${seen.n}&pl=${seen.text.length}"
        return ClaudeChatJson.events(JSONObject(request("GET", path, readTimeoutMs = (waitSeconds + 30) * 1000)))
    }

    fun interrupt(chat: String) {
        request("POST", "/api/v1/chat/interrupt", JSONObject().put("chat", chat))
    }

    /** Sets the chat's permission mode; Claude switches at once (a `mode` event confirms it). */
    fun setPermissionMode(chat: String, mode: PermissionMode) {
        request("POST", "/api/v1/chat/permission_mode", JSONObject().put("chat", chat).put("mode", mode.wire))
    }

    /** Allow once ([allow]) or Deny; [ClaudeApiException] `already_answered` if someone was first. */
    fun answerPermission(chat: String, id: String, allow: Boolean) {
        request("POST", "/api/v1/chat/permission", JSONObject().put("chat", chat).put("id", id).put("allow", allow))
    }

    /**
     * Reacts to Claude's message [seq] (an `assistant` event) with [emoji], one of [Reactions.ALL], replacing any
     * reaction before; null removes it. Returns whether it went to Claude as an answer (a turn).
     */
    fun react(chat: String, seq: Long, emoji: String?): Boolean {
        val body = JSONObject().put("chat", chat).put("seq", seq).put("emoji", emoji ?: JSONObject.NULL)
        return JSONObject(request("POST", "/api/v1/chat/react", body)).optBoolean("answer")
    }

    fun stopChat(chat: String) {
        request("POST", "/api/v1/chat/stop", JSONObject().put("chat", chat))
    }

    fun deleteChat(chat: String) {
        request("POST", "/api/v1/chat/delete", JSONObject().put("chat", chat))
    }

    /** One chunk of an upload; a chunk at the wrong offset fails with `wrong_offset` (see [ClaudeApiException.received]). */
    fun uploadChunk(chat: String, uploadId: String, name: String, offset: Long, total: Long, bytes: ByteArray,
                    length: Int = bytes.size): UploadProgress {
        val path = "/api/v1/upload?chat=${enc(chat)}&upload=${enc(uploadId)}&name=${enc(name)}&offset=$offset&total=$total"
        val body = if (length == bytes.size) bytes else bytes.copyOf(length)
        return ClaudeChatJson.upload(JSONObject(request("POST", path, rawBody = body,
            contentType = "application/octet-stream")))
    }

    /** Writes a chat file to [out], from byte [from] on (Range); returns the bytes written. */
    fun download(chat: String, fileId: String, out: OutputStream, from: Long = 0): Long {
        val path = "/api/v1/file?chat=${enc(chat)}&file=${enc(fileId)}"
        val headers = signedHeaders("GET", path, ByteArray(0)).toMutableMap()
        if (from > 0) headers["Range"] = "bytes=$from-"
        return NetRetry.retry { downloadOnce(path, headers, out) }
    }

    private fun downloadOnce(path: String, headers: Map<String, String>, out: OutputStream): Long {
        val conn = URL(baseUrl + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = false
        headers.forEach(conn::setRequestProperty)
        try {
            val status = conn.responseCode
            if (status !in 200..299) {
                val text = conn.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                val json = runCatching { JSONObject(text) }.getOrNull()
                throw ClaudeApiException(status, json?.optString("code").orEmpty(),
                    json?.optString("error")?.ifBlank { null } ?: "HTTP $status")
            }
            return conn.inputStream.use { it.copyTo(out) }
        } finally {
            conn.disconnect()
        }
    }

    private fun action(folder: String, action: String, extra: JSONObject = JSONObject()): ClaudeActionResult {
        val body = JSONObject().put("folder", folder).put("action", action)
        extra.keys().forEach { body.put(it, extra.get(it)) }
        return ClaudeHostJson.action(JSONObject(request("POST", "/api/v1/action", body)))
    }

    private fun request(
        method: String,
        path: String,
        body: JSONObject? = null,
        rawBody: ByteArray? = null,
        contentType: String = "application/json",
        readTimeoutMs: Int = 120_000,
    ): String {
        val bytes = rawBody ?: body?.toString()?.toByteArray(Charsets.UTF_8)
        val headers = signedHeaders(method, path, bytes ?: ByteArray(0))
        return send(baseUrl + path, method, bytes, headers, contentType, readTimeoutMs)
    }

    private fun signedHeaders(method: String, path: String, bytes: ByteArray): Map<String, String> {
        val timestamp = clock().toString()
        val nonce = ClaudeSigner.newNonce()
        return mapOf(
            "X-CC-Device" to deviceName,
            "X-CC-Timestamp" to timestamp,
            "X-CC-Nonce" to nonce,
            "X-CC-Signature" to ClaudeSigner.signature(secretHex, method, path, timestamp, nonce, bytes),
        ) + versionHeader(appVersion)
    }

    companion object {
        const val API_VERSION = 1

        fun baseUrl(host: String, port: Int) = "http://${formatHostForUrl(host)}:$port"

        /** Informational only, so not signed (API.md): the agent just logs it and lists it in info. */
        private fun versionHeader(appVersion: String?): Map<String, String> =
            appVersion?.trim()?.takeIf { it.isNotEmpty() }?.let { mapOf("X-App-Version" to it) } ?: emptyMap()

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        /**
         * Pairs this phone with the agent using the one-time code `benchyard-agent pair` printed. [secretHex] is
         * the new secret (from [ClaudeSigner.newSecret]); store it only once this returns.
         */
        fun pair(host: String, port: Int, deviceName: String, secretHex: String, code: String,
                 appVersion: String? = null): ClaudeHostInfo {
            val body = JSONObject().put("deviceName", deviceName).put("secret", secretHex).put("code", code.trim())
            val text = send(baseUrl(host, port) + "/api/v1/pair", "POST", body.toString().toByteArray(Charsets.UTF_8),
                versionHeader(appVersion))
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

        private fun send(
            url: String,
            method: String,
            body: ByteArray?,
            headers: Map<String, String>,
            contentType: String = "application/json",
            readTimeoutMs: Int = 120_000,
        ): String = NetRetry.retry { sendOnce(url, method, body, headers, contentType, readTimeoutMs) }

        private fun sendOnce(
            url: String,
            method: String,
            body: ByteArray?,
            headers: Map<String, String>,
            contentType: String,
            readTimeoutMs: Int,
        ): String {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            // Starting a session waits for it (up to ~90 s on the agent); a clone can take longer.
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Accept", "application/json")
            headers.forEach(conn::setRequestProperty)
            try {
                // PUT and DELETE need the CSRF header like POST (API.md, Memory), even without a body.
                if (method != "GET") conn.setRequestProperty("X-Requested-With", "claude-rc-web")
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", contentType)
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
                        message.ifBlank { "HTTP $status ${conn.responseMessage.orEmpty()}".trim() },
                        json?.optLong("received", -1L) ?: -1L)
                }
                // Every answer is JSON: an empty one is a connection lost as the agent went away (a restart), to retry.
                if (text.isBlank()) throw IOException("The PC's answer was cut off.")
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
        mode = ClaudeMode.of(o.optString("mode")),
        trusted = o.optBoolean("trusted"),
        lastUsed = if (o.has("lastUsed") && !o.isNull("lastUsed")) o.optLong("lastUsed") else null,
    )

    fun info(o: JSONObject) = ClaudeHostInfo(
        agentVersion = o.optString("agentVersion"),
        apiVersion = o.optInt("apiVersion"),
        hostname = o.optString("hostname"),
        defaults = defaults(o.optJSONObject("defaults")),
        user = o.nullableString("user"),
        features = o.optJSONArray("features")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet(),
        ffmpeg = o.optJSONObject("capabilities")?.optBoolean("ffmpeg") == true,
        whisper = o.optJSONObject("capabilities")?.optBoolean("whisper") == true,
        apiKeyPresent = o.optBoolean("apiKeyPresent"),
    )

    fun folders(o: JSONObject): ClaudeFolders {
        val a = o.optJSONArray("folders")
        val list = if (a == null) emptyList() else (0 until a.length()).map { folder(a.getJSONObject(it)) }
        return ClaudeFolders(list, defaults(o.optJSONObject("defaults")), o.nullableString("user"))
    }

    fun action(o: JSONObject) = ClaudeActionResult(o.optInt("code"), o.optString("output"), folder(o.getJSONObject("status")))

    fun trusted(o: JSONObject) = ClaudeActionResult(0, "", folder(o.getJSONObject("status")))

    fun create(o: JSONObject) = ClaudeCreateResult(o.optString("output"), folder(o.getJSONObject("status")))

    fun updateCheck(o: JSONObject) = ClaudeUpdateCheck(
        current = o.optString("current"),
        latest = o.nullableString("latest"),
        tag = o.nullableString("tag"),
        available = o.optBoolean("available"),
    )

    fun updateResult(o: JSONObject) = ClaudeUpdateResult(o.optString("from"), o.optString("to"), o.optBoolean("updated"), o.optString("output"))
}

/** The agent's log shipping (linux-agent/API.md "Logs"); the token never comes back. */
data class AgentLogs(
    val configured: Boolean,
    val url: String,
    val user: String,
    val tokenSet: Boolean,
    val lastPushEpochSeconds: Long?,
    val lastError: String?,
    val shipped: Long,
)

object AgentLogsJson {
    fun parse(o: JSONObject) = AgentLogs(
        configured = o.optBoolean("configured"),
        url = o.optString("url"),
        user = o.optString("user"),
        tokenSet = o.optBoolean("tokenSet"),
        lastPushEpochSeconds = if (o.isNull("lastPush")) null else o.optLong("lastPush").takeIf { it > 0 },
        lastError = if (o.isNull("lastError")) null else o.optString("lastError").ifBlank { null },
        shipped = o.optLong("shipped"),
    )
}
