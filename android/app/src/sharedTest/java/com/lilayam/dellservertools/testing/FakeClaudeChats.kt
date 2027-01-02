package com.lilayam.dellservertools.testing

import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

/**
 * The in-app chats of [FakeClaudeHost] (linux-agent/API.md "In-app chats"), with a scripted Claude that answers like
 * linux-agent/tests/fake_claude.py: a voice message gets `<spoken>Yes, I can hear you.</spoken> You said: <text>`, a
 * typed one `You said: <text>`. Words in the message pick other turns: "permission" asks to run a command,
 * "share" shares a file, "slow" works until it is stopped, "compact" answers and then compacts the conversation like
 * an agent with `auto_compact` (no turn_end of its own). [replies] overrides the next answers.
 */
class FakeClaudeChats {
    companion object {
        val REACTIONS = listOf("👍", "❤️", "✅", "😂", "🙏", "🚀", "👎")
    }

    class Refused(val status: Int, val code: String, message: String, val received: Long? = null) : Exception(message)

    data class Sent(val chat: String, val id: String, val text: String, val voice: Boolean, val files: List<String>)

    /** Every message the agent accepted, in order (duplicates left out), as the agent would hand it to Claude. */
    val sent = CopyOnWriteArrayList<Sent>()

    /** Claude's next whole replies, used in order before the scripted ones. */
    val replies = ConcurrentLinkedQueue<String>()

    /** "permissionId allow|deny" for each answer the app gave. */
    val answers = CopyOnWriteArrayList<String>()

    @Volatile
    var interrupts = 0

    /** "seq emoji" (or "seq none") for each `chat/react` the agent accepted, in order. */
    val reactions = CopyOnWriteArrayList<String>()

    /** Every permission mode the app asked for, in order. */
    val modes = CopyOnWriteArrayList<String>()

    /** False plays an account without Auto: asking for it leaves Claude in default, as Claude Code does. */
    @Volatile
    var autoAvailable = true

    /** The `t` of events from now on, instead of the fake's own clock; 0.0 plays older data without times. */
    @Volatile
    var eventTime: Double? = null

    /** The bytes of the file Claude shares for "share". */
    var sharedBytes: ByteArray = "line one of the report\nline two of the report\n".toByteArray()

    private class Chat(val id: String, val folder: String, val created: Long, val session: String) {
        var title = ""
        var used = created
        val events = mutableListOf<JSONObject>()
        var partial: JSONObject? = null
        var partialN = 0
        var running = true
        val ids = mutableSetOf<String>()
        var permission: String? = null
        var permissionVoice = false
        var slow = false
        var mode = "default"
        var released = false
        val queue = ArrayDeque<Sent>()
        /** Helper id -> its newest `helper` event fields, and its log lines (text kind to text). */
        val helpers = linkedMapOf<String, JSONObject>()
        val helperLines = mutableMapOf<String, MutableList<Pair<String, String>>>()
        val busy get() = permission != null || slow
    }

    private class Upload(val name: String, val total: Long) {
        val bytes = ByteArrayOutputStream()
        var file: JSONObject? = null
    }

    private val chats = linkedMapOf<String, Chat>()
    private val uploads = mutableMapOf<String, Upload>()
    private val files = mutableMapOf<String, Pair<JSONObject, ByteArray>>()
    private var counter = 0L

    private fun newId(n: Int): String {
        counter++
        return "%0${n}x".format(counter).takeLast(n)
    }

    private fun now() = 1_700_000_000L + counter

    @Synchronized
    fun ids(): List<String> = chats.keys.toList()

    @Synchronized
    fun list(folder: String?): List<JSONObject> =
        chats.values.filter { folder == null || it.folder == folder }.reversed().map(::info)

    private fun info(c: Chat) = JSONObject().put("id", c.id).put("folder", c.folder).put("title", renamed[c.session] ?: c.title)
        .put("created", c.created).put("updated", c.events.lastOrNull()?.optLong("t") ?: c.created)
        .put("continued", false).put("running", c.running).put("busy", c.busy).put("permissionMode", c.mode)
        .put("session", c.session).put("archived", c.session in archived).put("movedToRemoteControl", c.released)
        .put("helpers", c.helpers.values.count { it.optString("state") == "running" && it.optString("kind") == "agent" })

    @Synchronized
    fun start(folder: String, new: Boolean): JSONObject {
        val existing = chats.values.filter { it.folder == folder && it.session !in archived && !it.released }
            .maxByOrNull { it.used }
        val c = if (existing != null && !new) existing else newChat(folder)
        return opened(c)
    }

    private fun newChat(folder: String, session: String? = null): Chat {
        val c = Chat(newId(16), folder, now(), session ?: uuid())
        chats[c.id] = c
        return c
    }

    private fun opened(c: Chat): JSONObject {
        c.running = true
        c.released = false
        counter++
        c.used = now()
        archived -= c.session
        return info(c)
    }

    private fun uuid(): String {
        counter++
        return "00000000-0000-4000-8000-%012x".format(counter)
    }

    // ------------------------------------------------------------------ sessions (agent 1.4.0+)

    private data class Conversation(
        val session: String, val folder: String, val title: String, val updated: Long,
        val history: List<Pair<String, String>> = emptyList(),
    )

    /** Conversations that aren't in-app chats (Remote Control, terminal), as `claude --resume` would list them. */
    private val conversations = linkedMapOf<String, Conversation>()
    private val archived = mutableSetOf<String>()

    /** Adds a Remote Control or terminal conversation to [folder]; returns its session id. */
    @Synchronized
    fun addConversation(folder: String, title: String, updated: Long = now(),
                        history: List<Pair<String, String>> = emptyList()): String {
        val id = uuid()
        conversations[id] = Conversation(id, folder, title, updated, history)
        return id
    }

    /** The newest conversation of the folder (what Remote Control continues), or null. */
    @Synchronized
    fun newestConversation(folder: String): String? =
        sessionItems(folder, null).maxByOrNull { it.optLong("updated") }?.optString("session")

    private fun sessionItems(folder: String, archivedOnly: Boolean?): List<JSONObject> {
        val held = chats.values.filter { it.folder == folder }.associateBy { it.session }
        val ids = conversations.values.filter { it.folder == folder }.map { it.session } + held.keys
        return ids.distinct().filter { archivedOnly == null || (it in archived) == archivedOnly }.map { id ->
            val conv = conversations[id]
            val c = held[id]
            JSONObject().put("session", id).put("title", renamed[id] ?: c?.title?.ifBlank { null } ?: conv?.title ?: "")
                .put("updated", maxOf(conv?.updated ?: 0, c?.let { ch -> ch.events.lastOrNull()?.optLong("t") ?: ch.created } ?: 0))
                .put("archived", id in archived).put("chat", c?.id ?: JSONObject.NULL)
                .put("running", c?.running ?: false).put("busy", c?.busy ?: false)
                .put("remoteControl", rcSessions[folder] == id)
        }.sortedByDescending { it.optLong("updated") }
    }

    @Synchronized
    fun sessions(folder: String, archivedOnly: Boolean): List<JSONObject> = sessionItems(folder, archivedOnly)

    @Synchronized
    fun archive(folder: String, session: String, on: Boolean) {
        val held = chats.values.firstOrNull { it.folder == folder && it.session == session }
        if (held == null && conversations[session]?.folder != folder) throw Refused(404, "unknown_session", "unknown session")
        if (on && held?.busy == true) throw Refused(409, "busy", "Claude is working in this session.")
        if (on) held?.running = false
        if (on) archived += session else archived -= session
    }

    @Synchronized
    fun archivedIds(): Set<String> = archived.toSet()

    /** Names given with `sessions/rename` (agent 1.6.0+); they win over every other title, as on the PC. */
    private val renamed = mutableMapOf<String, String>()

    @Synchronized
    fun renamedTitle(session: String): String? = renamed[session]

    @Synchronized
    fun rename(folder: String, session: String, title: String?): String {
        val t = title?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
        if (t.isEmpty() || t.length > 80 || t.any { it.isISOControl() }) throw Refused(400, "bad_title", "Give a name of 1 to 80 characters on one line.")
        val held = chats.values.any { it.folder == folder && it.session == session }
        if (!held && conversations[session]?.folder != folder) throw Refused(404, "unknown_session", "unknown session")
        renamed[session] = t
        return t
    }

    /** The conversation Remote Control runs on per folder, after a move to Remote Control (agent 1.5.0+). */
    private val rcSessions = mutableMapOf<String, String>()

    @Synchronized
    fun rcSession(folder: String): String? = rcSessions[folder]

    /** Remote Control stopped in [folder]. */
    @Synchronized
    fun rcStopped(folder: String) {
        rcSessions -= folder
    }

    /** `sessions/remote_control`: its chat sleeps and lets go of it, Remote Control runs on it. */
    @Synchronized
    fun moveToRemoteControl(folder: String, session: String) {
        val held = chats.values.firstOrNull { it.folder == folder && it.session == session }
        if (held == null && conversations[session]?.folder != folder) throw Refused(404, "unknown_session", "unknown session")
        if (held != null && conversations[session] == null && held.events.none { it.optString("type") == "user" }) {
            throw Refused(409, "empty_session", "Nothing to continue yet: send a message in this session first.")
        }
        if (held?.busy == true) throw Refused(409, "busy", "Claude is working in this session; move it once it's done.")
        held?.running = false
        held?.released = true
        archived -= session
        rcSessions[folder] = session
    }

    @Synchronized
    fun openChat(folder: String, id: String): JSONObject {
        val c = chats[id]?.takeIf { it.folder == folder } ?: throw Refused(404, "unknown_chat", "This session no longer exists on the PC.")
        return opened(c)
    }

    @Synchronized
    fun openSession(folder: String, session: String): JSONObject {
        chats.values.firstOrNull { it.folder == folder && it.session == session }?.let { return opened(it) }
        val conv = conversations[session]
        if (conv?.folder != folder) throw Refused(404, "unknown_session", "This conversation no longer exists on the PC.")
        val c = newChat(folder, session)
        // Like the agent (1.5.0+): a chat on a conversation from elsewhere shows its turns so far, marked `history`.
        conv.history.forEachIndexed { i, (prompt, reply) ->
            emit(c, "user", JSONObject().put("id", "h$i").put("text", prompt).put("voice", false)
                .put("files", JSONArray()).put("history", true))
            emit(c, "assistant", JSONObject().put("text", reply).put("history", true))
            emit(c, "turn_end", JSONObject().put("ok", true).put("interrupted", false).put("history", true))
        }
        return opened(c)
    }

    @Synchronized
    fun isHeld(folder: String, session: String) = chats.values.any { it.folder == folder && it.session == session }

    /** The conversation an in-app chat is on. */
    @Synchronized
    fun sessionOf(chatId: String): String = chat(chatId).session

    @Synchronized
    fun sessionOfOrNull(chatId: String): String? = chats[chatId]?.session

    private fun chat(id: String) = chats[id] ?: throw Refused(400, "unknown_chat", "unknown chat")

    private fun emit(c: Chat, type: String, fields: JSONObject = JSONObject()): JSONObject {
        val e = JSONObject(fields.toString()).put("seq", (c.events.lastOrNull()?.optLong("seq") ?: 0) + 1)
            .put("t", eventTime ?: now().toDouble()).put("type", type)
        c.events += e
        return e
    }

    @Synchronized
    fun send(req: JSONObject): JSONObject {
        val c = chat(req.optString("chat"))
        val id = req.optString("id")
        if (!Regex("[A-Za-z0-9_-]{8,64}").matches(id)) throw Refused(400, "bad_request", "bad id")
        if (id in c.ids) return JSONObject().put("ok", true).put("duplicate", true)
        val fileIds = req.optJSONArray("files")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        val fileObjects = fileIds.map { files["${c.id}/$it"]?.first ?: throw Refused(400, "unknown_file", "unknown file") }
        val text = req.optString("text")
        if (text.length > 100_000) throw Refused(400, "bad_request", "text: a string of at most 100000 characters")
        if (text.isEmpty() && fileIds.isEmpty()) throw Refused(400, "bad_request", "empty message")
        c.ids += id
        if (c.title.isEmpty()) c.title = text.take(60)
        val m = Sent(c.id, id, text, req.optBoolean("voice"), fileIds)
        sent += m
        val e = emit(c, "user", JSONObject().put("id", id).put("text", text).put("voice", m.voice)
            .put("files", JSONArray(fileObjects)))
        if (c.busy) c.queue.addLast(m) else turn(c, m)
        return JSONObject().put("ok", true).put("duplicate", false).put("seq", e.getLong("seq"))
    }

    private fun turn(c: Chat, m: Sent) {
        val scripted = replies.poll()
        val words = m.text.lowercase()
        when {
            scripted != null -> finish(c, scripted)
            "permission" in words -> {
                val pid = newId(16)
                c.permission = pid
                c.permissionVoice = m.voice
                emit(c, "permission", JSONObject().put("id", pid).put("tool", "Bash").put("summary", "Bash: npm test")
                    .put("detail", "npm test"))
            }
            "share" in words -> {
                val fid = newId(32)
                val f = JSONObject().put("fileId", fid).put("name", "report.txt").put("size", sharedBytes.size)
                    .put("mime", "text/plain")
                files["${c.id}/$fid"] = f to sharedBytes
                emit(c, "file", JSONObject(f.toString()).put("caption", "The report"))
                finish(c, if (m.voice) "<spoken>I sent you the report.</spoken> It's report.txt." else "Here is the report.")
            }
            "compact" in words -> {
                finish(c, "You said: ${m.text}")
                emit(c, "compact", JSONObject().put("state", "running").put("before", 182_000))
                emit(c, "compact", JSONObject().put("state", "done").put("before", 182_000).put("after", 21_700))
            }
            "helpers" in words -> {
                // Two helper agents, as Claude hands work off: each an Agent call, then its helper running.
                for ((n, what) in listOf("tests" to "Run the tests", "logs" to "Read the CI logs")) {
                    val tool = "toolu_$n"
                    emit(c, "tool", JSONObject().put("id", tool).put("name", "Agent").put("summary", "Agent: $what"))
                    helper(c, "h$n", tool, what, "running", step = "", started = (eventTime ?: now().toDouble()))
                    emit(c, "tool_done", JSONObject().put("id", tool).put("error", false))
                }
                finish(c, if (m.voice) "<spoken>Two helpers are on it.</spoken>" else "I started two helpers: one runs the tests, one reads the CI logs.")
            }
            "slow" in words -> {
                c.slow = true
                setPartial(c, "Working on it")
            }
            else -> {
                val names = m.files.mapNotNull { files["${c.id}/$it"]?.first?.optString("name") }
                val said = "You said: ${m.text}" + if (names.isEmpty()) "" else " (files: ${names.joinToString()})"
                finish(c, if (m.voice) "<spoken>Yes, I can hear you.</spoken> $said" else said)
            }
        }
    }

    private fun finish(c: Chat, reply: String, ok: Boolean = true, interrupted: Boolean = false) {
        setPartial(c, null)
        if (reply.isNotEmpty()) emit(c, "assistant", JSONObject().put("text", reply))
        emit(c, "turn_end", JSONObject().put("ok", ok).put("interrupted", interrupted))
        next(c)
    }

    private fun next(c: Chat) {
        if (!c.busy) c.queue.removeFirstOrNull()?.let { turn(c, it) }
    }

    private fun setPartial(c: Chat, text: String?) {
        c.partial = text?.let { JSONObject().put("n", ++c.partialN).put("text", it) }
    }

    /** Claude's reply so far, as `partial` (while a slow turn runs). */
    @Synchronized
    fun typing(chatId: String, text: String) = setPartial(chat(chatId), text)

    /** A helper finished and woke Claude, which replies [reply] with no message of ours (a `woke` turn). */
    @Synchronized
    fun wake(chatId: String, reply: String) {
        val c = chat(chatId)
        emit(c, "assistant", JSONObject().put("text", reply))
        emit(c, "turn_end", JSONObject().put("ok", true).put("interrupted", false).put("woke", true))
    }

    private fun helper(c: Chat, id: String, tool: String?, description: String, state: String, step: String,
                       started: Double, summary: String = "", tools: Int = 0) {
        val h = JSONObject().put("id", id).put("tool", tool ?: JSONObject.NULL).put("kind", "agent")
            .put("description", description).put("state", state).put("step", step).put("tools", tools)
            .put("started", started).put("ended", if (state == "running") JSONObject.NULL else maxOf(started, System.currentTimeMillis() / 1000.0))
            .put("summary", summary)
        c.helpers[id] = h
        emit(c, "helper", h)
    }

    /** Helper [id] moves on to [step], with [line] added to its log (as the agent logs at most every few seconds). */
    @Synchronized
    fun helperStep(chatId: String, id: String, step: String, line: String = step) {
        val c = chat(chatId)
        val h = c.helpers[id] ?: error("no helper $id")
        c.helperLines.getOrPut(id) { mutableListOf() } += "tool" to line
        helper(c, id, h.optString("tool"), h.optString("description"), "running", step, h.optDouble("started"),
            tools = h.optInt("tools") + 1)
    }

    /** Helper [id] wrote [text] (its log only, never the chat). */
    @Synchronized
    fun helperSaid(chatId: String, id: String, text: String, kind: String = "text") {
        chat(chatId).helperLines.getOrPut(id) { mutableListOf() } += kind to text
    }

    /** Helper [id] ended ([state]: completed, failed or stopped) with [summary]. */
    @Synchronized
    fun helperEnd(chatId: String, id: String, state: String, summary: String) {
        val c = chat(chatId)
        val h = c.helpers[id] ?: error("no helper $id")
        helper(c, id, h.optString("tool"), h.optString("description"), state, h.optString("step"), h.optDouble("started"),
            summary = summary, tools = h.optInt("tools"))
    }

    @Volatile
    var helperReads = 0

    /** `GET chat/helper` like the agent: the helper's state and its log lines after [after]. */
    @Synchronized
    fun helperLog(chatId: String, id: String, after: Int): JSONObject {
        helperReads++
        val c = chat(chatId)
        if (!Regex("[A-Za-z0-9_-]{1,80}").matches(id)) throw Refused(400, "bad_request", "helper is a task id")
        val h = c.helpers[id] ?: throw Refused(404, "unknown_helper", "unknown helper")
        val lines = c.helperLines[id].orEmpty().mapIndexed { i, (kind, text) ->
            JSONObject().put("n", i + 1).put("t", h.optDouble("started") + i).put("kind", kind).put("text", text)
        }
        val page = lines.drop(after)
        return JSONObject().put("helper", h).put("lines", JSONArray(page))
            .put("last", if (page.isEmpty()) after else page.last().getInt("n")).put("more", false)
    }

    /** A slow turn finishes with [reply]. */
    @Synchronized
    fun finishSlow(chatId: String, reply: String) {
        val c = chat(chatId)
        c.slow = false
        finish(c, reply)
    }

    @Synchronized
    fun answer(chatId: String, id: String, allow: Boolean) {
        val c = chat(chatId)
        if (!Regex("[0-9a-f]{16}").matches(id)) throw Refused(400, "bad_request", "bad id")
        if (c.permission != id) throw Refused(409, "already_answered", "already answered")
        answers += "$id ${if (allow) "allow" else "deny"}"
        c.permission = null
        emit(c, "permission_answer", JSONObject().put("id", id).put("allow", allow))
        if (allow) {
            emit(c, "tool", JSONObject().put("id", "toolu_1").put("name", "Bash").put("summary", "Bash: npm test"))
            emit(c, "tool_done", JSONObject().put("id", "toolu_1").put("error", false))
            finish(c, if (c.permissionVoice) "<spoken>Done, all 12 tests pass.</spoken> npm test: 12 passed." else "npm test: 12 passed.")
        } else {
            finish(c, if (c.permissionVoice) "<spoken>OK, I won't run it.</spoken>" else "OK, I won't run it.")
        }
    }

    /**
     * `chat/react` like the agent 1.6.3+: only an assistant event, only the listed emoji (null removes); 👍/👎 on
     * the latest reply of an idle chat with nothing said since goes to Claude as a reaction `user` message (a turn).
     */
    /** The chat's runner is on older code and busy (the agent's `runner_outdated`): ops it doesn't know wait. */
    @Volatile
    var outdated = false

    @Synchronized
    fun react(req: JSONObject): JSONObject {
        val c = chat(req.optString("chat"))
        if (outdated) throw Refused(409, "runner_outdated",
            "This chat is still on older code and will update when Claude finishes the current task.")
        if (!req.has("emoji")) throw Refused(400, "bad_request", "emoji is required")
        val emoji = if (req.isNull("emoji")) null else req.optString("emoji")
        if (emoji != null && emoji !in REACTIONS) throw Refused(400, "bad_request", "emoji not allowed")
        val target = req.opt("seq") as? Number ?: throw Refused(400, "bad_request", "seq must be a number")
        val seq = target.toLong()
        val reacted = c.events.firstOrNull { it.optLong("seq") == seq && it.optString("type") == "assistant" }
            ?: throw Refused(404, "unknown_message", "seq isn't one of Claude's messages here")
        val current = c.events.lastOrNull { it.optString("type") == "reaction" && it.optLong("target") == seq }
            ?.let { if (it.isNull("emoji")) null else it.optString("emoji") }
        if (current == emoji) return JSONObject().put("ok", true).put("answer", false).put("seq", JSONObject.NULL)
        val lastAssistant = c.events.lastOrNull { it.optString("type") == "assistant" }?.optLong("seq")
        val lastUser = c.events.lastOrNull { it.optString("type") == "user" }?.optLong("seq") ?: 0
        val answer = emoji in listOf("👍", "👎") && seq == lastAssistant && seq > lastUser && !c.busy && c.queue.isEmpty()
        reactions += "$seq ${emoji ?: "none"}"
        val e = emit(c, "reaction", JSONObject().put("target", seq).put("emoji", emoji ?: JSONObject.NULL).put("answer", answer))
        if (answer) {
            val text = "[Reaction] $emoji on your message: \"${reacted.optString("text").take(200)}\""
            val m = Sent(c.id, "reaction-" + newId(16), text, false, emptyList())
            c.ids += m.id
            sent += m
            emit(c, "user", JSONObject().put("id", m.id).put("text", text).put("voice", false).put("files", JSONArray())
                .put("reaction", true).put("emoji", emoji).put("target", seq))
            turn(c, m)
        }
        return JSONObject().put("ok", true).put("answer", answer).put("seq", e.getLong("seq"))
    }

    /** `chat/permission_mode`: only the four modes; the switch shows as a `mode` event, like the agent. */
    @Synchronized
    fun setMode(chatId: String, mode: String) {
        val c = chat(chatId)
        if (mode !in listOf("default", "acceptEdits", "plan", "auto")) throw Refused(400, "bad_request", "bad mode")
        modes += mode
        val actual = if (mode == "auto" && !autoAvailable) "default" else mode
        if (actual == c.mode && actual == mode) return
        c.mode = actual
        emit(c, "mode", JSONObject().put("mode", actual).apply { if (actual != mode) put("requested", mode) })
    }

    @Synchronized
    fun interrupt(chatId: String) {
        val c = chat(chatId)
        interrupts++
        c.queue.clear()
        c.permission?.let { emit(c, "permission_answer", JSONObject().put("id", it).put("allow", false).put("auto", true)) }
        val wasBusy = c.busy
        c.permission = null
        c.slow = false
        if (wasBusy) finish(c, "", ok = false, interrupted = true)
    }

    @Synchronized
    fun stop(chatId: String) {
        val c = chat(chatId)
        c.running = false
        emit(c, "status", JSONObject().put("state", "stopped"))
    }

    @Synchronized
    fun stopFolder(folder: String) = chats.values.filter { it.folder == folder && it.running }.forEach { stop(it.id) }

    @Synchronized
    fun delete(chatId: String) {
        chat(chatId)
        chats.remove(chatId)
    }

    @Synchronized
    fun page(q: Map<String, String>): JSONObject? {
        val c = chats[q["chat"]] ?: return null
        val after = q["after"]?.toLongOrNull() ?: 0
        val fresh = c.events.filter { it.getLong("seq") > after }
        val events = fresh.take(500)
        return JSONObject().put("events", JSONArray(events)).put("last", c.events.lastOrNull()?.optLong("seq") ?: 0)
            .put("more", fresh.size > events.size).put("partial", c.partial ?: JSONObject.NULL).put("chat", info(c))
    }

    /** The page's partial is the one the caller already shows. */
    fun unchanged(q: Map<String, String>, page: JSONObject): Boolean {
        val p = page.optJSONObject("partial")
        val n = q["pn"]?.toIntOrNull()
        val len = q["pl"]?.toIntOrNull()
        return if (p == null) n == null else n == p.optInt("n") && len == p.optString("text").length
    }

    @Synchronized
    fun upload(q: Map<String, String>, body: ByteArray): JSONObject {
        val c = chat(q["chat"].orEmpty())
        val uid = q["upload"].orEmpty()
        if (!Regex("[0-9a-f]{32}").matches(uid)) throw Refused(400, "bad_request", "bad upload id")
        val name = q["name"].orEmpty()
        val total = q["total"]?.toLongOrNull() ?: throw Refused(400, "bad_request", "bad total")
        val offset = q["offset"]?.toLongOrNull() ?: throw Refused(400, "bad_request", "bad offset")
        val u = uploads.getOrPut("${c.id}/$uid") { Upload(name, total) }
        u.file?.let { return JSONObject().put("received", total).put("done", true).put("file", it) }
        val have = u.bytes.size().toLong()
        if (offset != have) throw Refused(409, "wrong_offset", "expected offset $have", have)
        u.bytes.write(body)
        val received = u.bytes.size().toLong()
        if (received < total) return JSONObject().put("received", received).put("done", false)
        val f = JSONObject().put("fileId", uid).put("name", u.name).put("size", received).put("mime", mime(u.name))
        u.file = f
        files["${c.id}/$uid"] = f to u.bytes.toByteArray()
        return JSONObject().put("received", received).put("done", true).put("file", f)
    }

    /** The bytes of an uploaded file, as the PC stored them. */
    @Synchronized
    fun uploaded(chatId: String, fileId: String): ByteArray? = files["$chatId/$fileId"]?.second

    @Synchronized
    fun download(chatId: String, fileId: String, range: String?): MockResponse {
        val (f, bytes) = files["$chatId/$fileId"]
            ?: return MockResponse().setResponseCode(404).setHeader("Content-Type", "application/json")
                .setBody(JSONObject().put("error", "unknown file").put("code", "unknown_file").toString())
        val from = range?.let { Regex("bytes=(\\d+)-").matchEntire(it)?.groupValues?.get(1)?.toLong() } ?: 0
        if (from >= bytes.size && bytes.isNotEmpty()) {
            return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${bytes.size}")
        }
        val part = bytes.copyOfRange(from.toInt(), bytes.size)
        return MockResponse().setResponseCode(if (range != null) 206 else 200)
            .setHeader("Content-Type", f.optString("mime"))
            .setHeader("Content-Disposition", "attachment; filename=\"${f.optString("name")}\"")
            .apply { if (range != null) setHeader("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}") }
            .setBody(Buffer().write(part))
    }

    private fun mime(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "txt" -> "text/plain"
        "m4a" -> "audio/mp4"
        else -> "application/octet-stream"
    }
}
