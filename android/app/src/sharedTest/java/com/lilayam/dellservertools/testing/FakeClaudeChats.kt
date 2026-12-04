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
 * "share" shares a file, "slow" works until it is stopped. [replies] overrides the next answers.
 */
class FakeClaudeChats {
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

    /** Every permission mode the app asked for, in order. */
    val modes = CopyOnWriteArrayList<String>()

    /** False plays an account without Auto: asking for it leaves Claude in default, as Claude Code does. */
    @Volatile
    var autoAvailable = true

    /** The bytes of the file Claude shares for "share". */
    var sharedBytes: ByteArray = "line one of the report\nline two of the report\n".toByteArray()

    private class Chat(val id: String, val folder: String, val created: Long) {
        var title = ""
        val events = mutableListOf<JSONObject>()
        var partial: JSONObject? = null
        var partialN = 0
        var running = true
        val ids = mutableSetOf<String>()
        var permission: String? = null
        var permissionVoice = false
        var slow = false
        var mode = "default"
        val queue = ArrayDeque<Sent>()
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

    private fun info(c: Chat) = JSONObject().put("id", c.id).put("folder", c.folder).put("title", c.title)
        .put("created", c.created).put("updated", c.events.lastOrNull()?.optLong("t") ?: c.created)
        .put("continued", false).put("running", c.running).put("busy", c.busy).put("permissionMode", c.mode)

    @Synchronized
    fun start(folder: String, new: Boolean): JSONObject {
        val existing = chats.values.lastOrNull { it.folder == folder }
        val c = if (existing != null && !new) existing else Chat(newId(16), folder, now()).also { chats[it.id] = it }
        c.running = true
        return info(c)
    }

    private fun chat(id: String) = chats[id] ?: throw Refused(400, "unknown_chat", "unknown chat")

    private fun emit(c: Chat, type: String, fields: JSONObject = JSONObject()): JSONObject {
        val e = JSONObject(fields.toString()).put("seq", (c.events.lastOrNull()?.optLong("seq") ?: 0) + 1)
            .put("t", now().toDouble()).put("type", type)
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
