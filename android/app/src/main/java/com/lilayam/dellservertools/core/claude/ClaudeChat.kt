package com.lilayam.dellservertools.core.claude

import org.json.JSONArray
import org.json.JSONObject

/** How a folder runs Claude (linux-agent/API.md, folder status `mode`). */
enum class ClaudeMode(val wire: String) {
    /** Claude Code Remote Control: the Claude apps drive it; this app only starts and stops it. */
    REMOTE_CONTROL("rc"),

    /** In-app: this app chats and speaks with Claude Code directly through the agent. */
    IN_APP("app"),
    ;

    companion object {
        fun of(wire: String?): ClaudeMode = if (wire == "app") IN_APP else REMOTE_CONTROL
    }
}

/** One in-app chat on the PC (API.md, "GET /api/v1/chats"). */
data class ClaudeChatInfo(
    val id: String,
    val folder: String,
    val title: String,
    val created: Long,
    val updated: Long,
    /** It carries on a conversation that existed before (e.g. the Remote Control one). */
    val continued: Boolean,
    val running: Boolean,
    val busy: Boolean,
    /** The mode Claude is in (agent 1.3.0+); null from an older agent. */
    val permissionMode: PermissionMode? = null,
    /** Its conversation's id (agent 1.5.0+; null from an older agent). */
    val session: String? = null,
    /** Its conversation is archived (agent 1.5.0+). */
    val archived: Boolean = false,
    /** Moved to Remote Control and not opened in the app since (agent 1.5.0+). */
    val movedToRemoteControl: Boolean = false,
    /** Helper agents Claude has running in it (agent feature `helpers`; 0 from an older agent). */
    val helpers: Int = 0,
)

/** What [ClaudeHostClient.startChat] opens in a folder (`chat/start`, linux-agent/API.md). */
sealed interface ChatTarget {
    /** The chat used last (the first one continues the folder's newest conversation). */
    data object Last : ChatTarget

    /** A new conversation, next to the others. */
    data object New : ChatTarget

    data class Chat(val id: String) : ChatTarget

    /** A conversation of the folder from [ClaudeHostClient.sessions]: its chat, or a new chat resuming it. */
    data class Session(val session: String) : ChatTarget

    /** Stops the folder's Remote Control and continues its conversation (or [session]) in the app. */
    data class TakeOver(val session: String? = null) : ChatTarget
}

/** One Claude conversation in a folder (`GET sessions`): what `claude --resume` lists, plus in-app chats. */
data class ClaudeSession(
    val session: String,
    val title: String,
    val updated: Long,
    val archived: Boolean,
    /** The in-app chat on it, or null (a Remote Control or terminal conversation). */
    val chat: String?,
    val running: Boolean,
    val busy: Boolean,
    /** Remote Control is running on it, moved there from the app (agent 1.5.0+). */
    val remoteControl: Boolean = false,
)

/** What opening this session asks for: by conversation while Remote Control has it (the PC then offers to move it
 * back into the app), else its in-app chat, else the conversation. */
fun ClaudeSession.target(): ChatTarget = when {
    remoteControl -> ChatTarget.Session(session)
    chat != null -> ChatTarget.Chat(chat)
    else -> ChatTarget.Session(session)
}

/**
 * A chat's permission mode, the four the Claude app's mode sheet offers (`linux-agent/API.md`,
 * `chat/permission_mode`). Nothing that skips permission checks (bypassPermissions, dontAsk) is ever offered.
 */
enum class PermissionMode(val wire: String, val label: String, val description: String) {
    MANUAL("default", "Manual", "Always ask before making changes"),
    ACCEPT_EDITS("acceptEdits", "Accept edits", "Automatically accept all file edits"),
    PLAN("plan", "Plan", "Create a plan before making changes"),
    AUTO("auto", "Auto", "Claude handles permission decisions"),
    ;

    companion object {
        fun fromWire(s: String?): PermissionMode? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * The emoji a Claude message can get (linux-agent/API.md, `chat/react`, agent 1.6.3+). 👍 and 👎 on Claude's latest
 * message answer it (yes / no) without typing; the others tell Claude with the next message.
 */
object Reactions {
    val ALL = listOf("👍", "❤️", "✅", "😂", "🙏", "🚀", "👎")
}

data class ChatFile(val fileId: String, val name: String, val size: Long, val mime: String) {
    val isImage: Boolean get() = mime.startsWith("image/")
}

/** One event of a chat's history, as the agent numbers them (`seq`). */
sealed interface ChatEvent {
    val seq: Long
    val time: Double

    /** [emoji] is set when this is an answer reaction handed to Claude (agent 1.6.3+, `reaction: true`). */
    data class User(override val seq: Long, override val time: Double, val id: String, val text: String,
                    val voice: Boolean, val files: List<ChatFile>, val emoji: String? = null,
                    val target: Long? = null) : ChatEvent {
        val reaction: Boolean get() = emoji != null
    }

    data class Assistant(override val seq: Long, override val time: Double, val text: String) : ChatEvent

    data class Tool(override val seq: Long, override val time: Double, val id: String, val name: String,
                    val summary: String) : ChatEvent

    data class ToolDone(override val seq: Long, override val time: Double, val id: String, val error: Boolean) : ChatEvent

    data class Permission(override val seq: Long, override val time: Double, val id: String, val tool: String,
                          val summary: String, val detail: String) : ChatEvent

    data class PermissionAnswer(override val seq: Long, override val time: Double, val id: String, val allow: Boolean,
                                val auto: Boolean) : ChatEvent

    data class FileShared(override val seq: Long, override val time: Double, val file: ChatFile, val caption: String) : ChatEvent

    /** [woke]: a turn Claude started by itself when background work finished; it answers no [User] message. */
    data class TurnEnd(override val seq: Long, override val time: Double, val ok: Boolean, val interrupted: Boolean,
                       val error: String?, val woke: Boolean = false) : ChatEvent

    data class Status(override val seq: Long, override val time: Double, val state: String) : ChatEvent

    /**
     * The agent compacted the conversation to keep turns fast (feature `auto_compact`): [state] is `running`, `done`
     * or `failed`; [before]/[after] in tokens (0 when not given). It answers no message and has no [TurnEnd].
     */
    data class Compacted(override val seq: Long, override val time: Double, val state: String, val before: Long,
                         val after: Long) : ChatEvent

    /** The permission mode changed: [requested] when Claude is in another mode than asked (Auto not available). */
    data class ModeChanged(override val seq: Long, override val time: Double, val mode: String, val requested: String?) :
        ChatEvent

    /** The user reacted to Claude's message [target] with [emoji] (null: removed); [answer]: it went to Claude. */
    data class Reaction(override val seq: Long, override val time: Double, val target: Long, val emoji: String?,
                        val answer: Boolean) : ChatEvent

    /** A helper Claude started changed (agent feature `helpers`): the newest event for an id is its state now. */
    data class Helper(override val seq: Long, override val time: Double, val helper: ChatHelper) : ChatEvent

    /** A type this app doesn't know (a newer agent): kept for its seq, never shown. */
    data class Unknown(override val seq: Long, override val time: Double, val type: String) : ChatEvent
}

/** The reply Claude is typing right now; [n] changes with each new block. */
data class ChatPartial(val n: Int, val text: String)

data class ChatEventsPage(
    val events: List<ChatEvent>,
    val last: Long,
    val more: Boolean,
    val partial: ChatPartial?,
    val chat: ClaudeChatInfo?,
)

data class UploadProgress(val received: Long, val done: Boolean, val file: ChatFile?)

object ClaudeChatJson {
    fun chat(o: JSONObject) = ClaudeChatInfo(
        id = o.optString("id"),
        folder = o.optString("folder"),
        title = o.optString("title"),
        created = o.optLong("created"),
        updated = o.optLong("updated"),
        continued = o.optBoolean("continued"),
        running = o.optBoolean("running"),
        busy = o.optBoolean("busy"),
        permissionMode = PermissionMode.fromWire(o.optString("permissionMode")),
        session = o.optString("session").takeIf { !o.isNull("session") && it.isNotBlank() },
        archived = o.optBoolean("archived"),
        movedToRemoteControl = o.optBoolean("movedToRemoteControl"),
        helpers = o.optInt("helpers"),
    )

    fun chats(o: JSONObject): List<ClaudeChatInfo> = o.optJSONArray("chats").objects().map(::chat)

    fun session(o: JSONObject) = ClaudeSession(
        session = o.optString("session"),
        title = o.optString("title"),
        updated = o.optLong("updated"),
        archived = o.optBoolean("archived"),
        chat = o.optString("chat").takeIf { !o.isNull("chat") && it.isNotBlank() },
        running = o.optBoolean("running"),
        busy = o.optBoolean("busy"),
        remoteControl = o.optBoolean("remoteControl"),
    )

    fun sessions(o: JSONObject): List<ClaudeSession> = o.optJSONArray("sessions").objects().map(::session)

    fun file(o: JSONObject) = ChatFile(o.optString("fileId"), o.optString("name"), o.optLong("size"),
        o.optString("mime").ifBlank { "application/octet-stream" })

    fun event(o: JSONObject): ChatEvent {
        val seq = o.optLong("seq")
        val t = o.optDouble("t", 0.0)
        return when (val type = o.optString("type")) {
            "user" -> {
                val reaction = o.optBoolean("reaction") && o.optString("emoji").isNotEmpty() && !o.isNull("emoji")
                ChatEvent.User(seq, t, o.optString("id"), o.optString("text"), o.optBoolean("voice"),
                    o.optJSONArray("files").objects().map(::file),
                    emoji = if (reaction) o.optString("emoji") else null,
                    target = if (reaction && o.has("target")) o.optLong("target") else null)
            }
            "reaction" -> ChatEvent.Reaction(seq, t, o.optLong("target"),
                if (o.isNull("emoji")) null else o.optString("emoji").takeIf { it.isNotEmpty() }, o.optBoolean("answer"))
            "assistant" -> ChatEvent.Assistant(seq, t, o.optString("text"))
            "tool" -> ChatEvent.Tool(seq, t, o.optString("id"), o.optString("name"), o.optString("summary"))
            "tool_done" -> ChatEvent.ToolDone(seq, t, o.optString("id"), o.optBoolean("error"))
            "permission" -> ChatEvent.Permission(seq, t, o.optString("id"), o.optString("tool"), o.optString("summary"),
                o.optString("detail"))
            "permission_answer" -> ChatEvent.PermissionAnswer(seq, t, o.optString("id"), o.optBoolean("allow"),
                o.optBoolean("auto"))
            "file" -> ChatEvent.FileShared(seq, t, file(o), o.optString("caption"))
            "turn_end" -> ChatEvent.TurnEnd(seq, t, o.optBoolean("ok"), o.optBoolean("interrupted"),
                if (o.isNull("error")) null else o.optString("error").takeIf { it.isNotEmpty() }, o.optBoolean("woke"))
            "status" -> ChatEvent.Status(seq, t, o.optString("state"))
            "compact" -> ChatEvent.Compacted(seq, t, o.optString("state"), o.optLong("before"), o.optLong("after"))
            "helper" -> ChatEvent.Helper(seq, t, ChatHelpers.fromJson(o))
            "mode" -> ChatEvent.ModeChanged(seq, t, o.optString("mode"),
                if (o.isNull("requested")) null else o.optString("requested").takeIf { it.isNotEmpty() })
            else -> ChatEvent.Unknown(seq, t, type)
        }
    }

    fun events(o: JSONObject) = ChatEventsPage(
        events = o.optJSONArray("events").objects().map(::event),
        last = o.optLong("last"),
        more = o.optBoolean("more"),
        partial = o.optJSONObject("partial")?.let { ChatPartial(it.optInt("n"), it.optString("text")) },
        chat = o.optJSONObject("chat")?.let(::chat),
    )

    fun upload(o: JSONObject) = UploadProgress(o.optLong("received"), o.optBoolean("done"),
        o.optJSONObject("file")?.let(::file))

    /** Events in the form [event] reads, for the phone's own cache of a chat. */
    fun toJson(e: ChatEvent): JSONObject {
        val o = JSONObject().put("seq", e.seq).put("t", e.time)
        fun files(list: List<ChatFile>) = JSONArray(list.map(::fileJson))
        when (e) {
            is ChatEvent.User -> {
                o.put("type", "user").put("id", e.id).put("text", e.text).put("voice", e.voice).put("files", files(e.files))
                if (e.emoji != null) o.put("reaction", true).put("emoji", e.emoji).put("target", e.target ?: JSONObject.NULL)
            }
            is ChatEvent.Reaction -> o.put("type", "reaction").put("target", e.target)
                .put("emoji", e.emoji ?: JSONObject.NULL).put("answer", e.answer)
            is ChatEvent.Assistant -> o.put("type", "assistant").put("text", e.text)
            is ChatEvent.Tool -> o.put("type", "tool").put("id", e.id).put("name", e.name).put("summary", e.summary)
            is ChatEvent.ToolDone -> o.put("type", "tool_done").put("id", e.id).put("error", e.error)
            is ChatEvent.Permission -> o.put("type", "permission").put("id", e.id).put("tool", e.tool)
                .put("summary", e.summary).put("detail", e.detail)
            is ChatEvent.PermissionAnswer -> o.put("type", "permission_answer").put("id", e.id).put("allow", e.allow)
                .put("auto", e.auto)
            is ChatEvent.FileShared -> {
                fileJson(e.file).keys().forEach { o.put(it, fileJson(e.file).get(it)) }
                o.put("type", "file").put("caption", e.caption)
            }
            is ChatEvent.TurnEnd -> o.put("type", "turn_end").put("ok", e.ok).put("interrupted", e.interrupted)
                .put("error", e.error ?: JSONObject.NULL)
            is ChatEvent.Status -> o.put("type", "status").put("state", e.state)
            is ChatEvent.Compacted -> o.put("type", "compact").put("state", e.state).put("before", e.before)
                .put("after", e.after)
            is ChatEvent.ModeChanged -> o.put("type", "mode").put("mode", e.mode).put("requested", e.requested ?: JSONObject.NULL)
            is ChatEvent.Helper -> {
                val h = ChatHelpers.toJson(e.helper)
                h.keys().forEach { o.put(it, h.get(it)) }
                o.put("type", "helper")
            }
            is ChatEvent.Unknown -> o.put("type", e.type)
        }
        return o
    }

    fun fileJson(f: ChatFile): JSONObject =
        JSONObject().put("fileId", f.fileId).put("name", f.name).put("size", f.size).put("mime", f.mime)

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
}
