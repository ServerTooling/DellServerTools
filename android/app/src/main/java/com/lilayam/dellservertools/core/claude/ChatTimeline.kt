package com.lilayam.dellservertools.core.claude

/**
 * What Claude says out loud in speak mode. A voice message asks Claude to start its reply with
 * `<spoken>one or two short sentences</spoken>` (linux-agent/API.md, chat/send `voice`); only that part is spoken,
 * the rest stays in the chat for later.
 */
object SpokenText {
    /** Cap for the no-tags fallback: untagged reply text read aloud should stay brief. */
    const val MAX_CHARS = 300

    /**
     * Safety cap for a `<spoken>` part. Claude chose those words to be said, and "one or two short sentences" often
     * runs to 300-450 characters, so it is spoken whole; this only guards against a runaway part.
     */
    const val MAX_SPOKEN_CHARS = 1000
    private val SENTENCE_END = Regex("[.!?](?=\\s|$)")
    private val SPOKEN = Regex("<spoken>(.*?)</spoken>", RegexOption.DOT_MATCHES_ALL)
    private val TAGS = Regex("</?spoken>")

    /** The `<spoken>` part of [text], whitespace collapsed; null when it has none. */
    fun extract(text: String): String? =
        SPOKEN.find(text)?.groupValues?.get(1)?.let(::collapse)?.takeIf { it.isNotEmpty() }

    /** [text] for the screen: the tags removed, their words kept. */
    fun display(text: String): String = TAGS.replace(text, "").trim()

    /** The [text] after the `<spoken>` part (the details for the screen), or all of it without one. */
    fun details(text: String): String {
        val m = SPOKEN.find(text) ?: return text.trim()
        return text.substring(m.range.last + 1).trim()
    }

    /**
     * What to say for a turn's reply blocks: the first `<spoken>` part; failing that (Claude forgot), the first one
     * or two sentences of the reply as plain words.
     *
     * A `<spoken>` part is spoken whole up to [MAX_SPOKEN_CHARS]; past that it is cut at the last sentence end
     * before the cap, so the listener never hears half a sentence. The fallback is held to [MAX_CHARS], cut at a
     * word. A word cut (only when no sentence end is near enough) ends with "…".
     */
    fun forSpeech(blocks: List<String>): String {
        blocks.firstNotNullOfOrNull(::extract)?.let { return capSpoken(it) }
        val plain = plainWords(blocks.joinToString("\n"))
        if (plain.isEmpty()) return ""
        val sentences = Regex("(?<=[.!?])\\s+").split(plain).filter { it.isNotBlank() }
        val two = sentences.take(2).joinToString(" ")
        return cap(if (two.length <= MAX_CHARS) two else sentences.first(), MAX_CHARS)
    }

    /** Markdown, code and links turned into words a voice can read. */
    fun plainWords(text: String): String {
        var t = text
        t = Regex("```.*?(```|$)", RegexOption.DOT_MATCHES_ALL).replace(t, " ")
        t = Regex("`([^`]*)`").replace(t, "$1")
        t = Regex("\\[([^]]+)]\\([^)]*\\)").replace(t, "$1")
        t = Regex("https?://\\S+").replace(t, "a link")
        t = Regex("(?m)^\\s*([#>*+-]|\\d+\\.)\\s+").replace(t, "")
        t = Regex("[*_~#|]").replace(t, "")
        return collapse(TAGS.replace(t, ""))
    }

    private fun capSpoken(s: String): String {
        if (s.length <= MAX_SPOKEN_CHARS) return s
        // Matched against the whole string so "3.14" cut after "3." does not count as a sentence end.
        val end = SENTENCE_END.findAll(s).map { it.range.first }.takeWhile { it < MAX_SPOKEN_CHARS }.lastOrNull()
        return if (end != null && end >= MAX_SPOKEN_CHARS / 2) s.substring(0, end + 1) else cap(s, MAX_SPOKEN_CHARS)
    }

    private fun cap(s: String, max: Int): String {
        if (s.length <= max) return s
        val cut = s.substring(0, max)
        val space = cut.lastIndexOf(' ')
        return (if (space > max / 2) cut.substring(0, space) else cut).trimEnd(',', ';', ':') + "…"
    }

    private fun collapse(s: String) = s.replace(Regex("\\s+"), " ").trim()
}

/** A message the phone hasn't had confirmed by the PC yet. */
data class OutgoingMessage(
    val id: String,
    val text: String,
    val voice: Boolean,
    val files: List<ChatFile>,
    val failed: Boolean = false,
    /** Why the PC refused it, in a plain sentence, when that is known ([ChatSendFailure]); null for older cached ones. */
    val failReason: String? = null,
)

/** One row of the chat screen, built from the events by [ChatTimeline.build]. */
sealed interface ChatItem {
    val key: String

    /** [time] is when the PC got it (Unix seconds); 0 while it is still the phone's own, or from older data. */
    data class Message(override val key: String, val text: String, val voice: Boolean, val files: List<ChatFile>,
                       val pending: Boolean = false, val failed: Boolean = false, val time: Double = 0.0,
                       val failReason: String? = null) : ChatItem

    /**
     * Claude's reply in one turn (its text blocks). [spoken] is what was said aloud, for a voice turn. [seq] is the
     * block a reaction goes on (the one holding [reaction], else the last); null while it is still being typed.
     * [time] is its last block's (when Claude finished saying it); 0 while typed, or from older data.
     */
    data class Reply(override val key: String, val text: String, val spoken: String?, val voice: Boolean,
                     val seq: Long? = null, val reaction: String? = null, val time: Double = 0.0) : ChatItem

    /** An answer reaction the PC handed to Claude: shown as a small "👍 reacted" line, not a bubble. */
    data class Reacted(override val key: String, val emoji: String) : ChatItem {
        val text: String get() = "$emoji reacted"
    }

    /** Tool calls in a row, shown as one collapsed line. */
    data class Tools(override val key: String, val tools: List<ToolCall>) : ChatItem {
        val running: Boolean get() = tools.any { !it.done }
        val summary: String
            get() {
                val counts = tools.groupingBy { verb(it.name) }.eachCount()
                return counts.entries.joinToString(" · ") { (verb, n) -> verb.phrase(n) }
            }
    }

    data class Permission(override val key: String, val id: String, val tool: String, val summary: String,
                          val detail: String, val answer: Boolean?, val auto: Boolean) : ChatItem {
        val open: Boolean get() = answer == null
    }

    data class SharedFile(override val key: String, val file: ChatFile, val caption: String) : ChatItem

    /** A turn that didn't finish normally. */
    data class Ended(override val key: String, val interrupted: Boolean, val error: String?) : ChatItem

    /** The agent summarized the conversation to keep Claude quick: "Summarized to stay fast (180k → 22k)". */
    data class Compacted(override val key: String, val before: Long, val after: Long) : ChatItem {
        val text: String
            get() = if (before > 0 && after > 0) "Summarized to stay fast (${tokens(before)} → ${tokens(after)})"
            else "Summarized to stay fast"

        private fun tokens(n: Long) = if (n < 1000) "$n" else "${(n + 500) / 1000}k"
    }

    /** The permission mode changed; [requested] when Claude couldn't use the mode asked for. */
    data class ModeChange(override val key: String, val mode: PermissionMode, val requested: PermissionMode?) : ChatItem {
        val text: String
            get() = if (requested != null) "${requested.label} isn't available here, so Claude is in ${mode.label}"
            else "Mode: ${mode.label}"
    }
}

/** [helper]: the helper this call started (an Agent call, agent feature `helpers`), whose log the row can open. */
data class ToolCall(val id: String, val name: String, val summary: String, val done: Boolean, val error: Boolean,
                    val helper: String? = null)

/** How a group of tool calls reads collapsed: "Ran 2 commands · Read 3 files". */
enum class ToolVerb(private val one: String, private val many: String) {
    RAN("Ran 1 command", "Ran %d commands"),
    READ("Read 1 file", "Read %d files"),
    EDITED("Edited 1 file", "Edited %d files"),
    SEARCHED("Searched 1 time", "Searched %d times"),
    WEB("Looked up 1 page", "Looked up %d pages"),
    AGENT("Ran 1 agent", "Ran %d agents"),
    OTHER("Used 1 tool", "Used %d tools"),
    ;

    fun phrase(n: Int) = if (n == 1) one else many.format(n)
}

fun verb(tool: String): ToolVerb = when (tool) {
    "Bash", "BashOutput", "KillShell" -> ToolVerb.RAN
    "Read", "NotebookRead" -> ToolVerb.READ
    "Edit", "Write", "MultiEdit", "NotebookEdit" -> ToolVerb.EDITED
    "Grep", "Glob", "LS" -> ToolVerb.SEARCHED
    "WebFetch", "WebSearch" -> ToolVerb.WEB
    "Task", "Agent" -> ToolVerb.AGENT
    else -> ToolVerb.OTHER
}

data class ChatView(
    val items: List<ChatItem>,
    /** The mode Claude is in, from the latest `mode` event; null when the history has none. */
    val mode: PermissionMode? = null,
    /** Claude is working on a turn (a message without its turn_end). */
    val busy: Boolean,
    /** The permission question waiting for an answer, if any. */
    val openPermission: ChatItem.Permission?,
    /** The helpers Claude started here (agent feature `helpers`), running ones first ([ChatHelpers.from]). */
    val helpers: List<ChatHelper> = emptyList(),
)

object ChatTimeline {
    /**
     * The chat screen's rows from the agent's [events] (in seq order), the reply being typed ([partial]) and the
     * phone's [outgoing] messages the agent hasn't confirmed yet.
     */
    fun build(events: List<ChatEvent>, partial: ChatPartial?, outgoing: List<OutgoingMessage>): ChatView {
        val items = mutableListOf<ChatItem>()
        val answers = events.filterIsInstance<ChatEvent.PermissionAnswer>().associateBy { it.id }
        val toolDone = events.filterIsInstance<ChatEvent.ToolDone>().associateBy { it.id }
        val helpers = ChatHelpers.from(events)
        val helperOf = helpers.filter { it.tool != null }.associate { it.tool to it.id }
        // Each Claude message's reaction now: the latest `reaction` event for it wins (null: removed).
        val reactions = HashMap<Long, String?>()
        events.filterIsInstance<ChatEvent.Reaction>().forEach { reactions[it.target] = it.emoji }
        var replyBlocks = mutableListOf<String>()
        val replySeqs = mutableListOf<Long>()
        var replyKey = ""
        var replyTime = 0.0
        var voiceTurn = false
        var tools = mutableListOf<ToolCall>()
        var toolsKey = ""
        var open = 0
        val confirmed = HashSet<String>()

        fun flushReply() {
            if (replyBlocks.isNotEmpty()) {
                val text = replyBlocks.joinToString("\n\n")
                val reacted = replySeqs.lastOrNull { reactions[it] != null }
                items += ChatItem.Reply(replyKey, SpokenText.display(text),
                    if (voiceTurn) SpokenText.forSpeech(replyBlocks) else null, voiceTurn,
                    seq = reacted ?: replySeqs.last(), reaction = reacted?.let { reactions[it] }, time = replyTime)
                replyBlocks = mutableListOf()
                replySeqs.clear()
            }
        }

        fun flushTools() {
            if (tools.isNotEmpty()) {
                items += ChatItem.Tools(toolsKey, tools)
                tools = mutableListOf()
            }
        }

        for (e in events) {
            when (e) {
                is ChatEvent.User -> {
                    flushTools(); flushReply()
                    confirmed += e.id
                    items += if (e.emoji != null) ChatItem.Reacted("u${e.seq}", e.emoji)
                    else ChatItem.Message("u${e.seq}", e.text, e.voice, e.files, time = e.time)
                    voiceTurn = e.voice
                    open++
                }
                is ChatEvent.Assistant -> {
                    flushTools()
                    if (replyBlocks.isEmpty()) replyKey = "a${e.seq}"
                    replyBlocks += e.text
                    replySeqs += e.seq
                    replyTime = e.time
                }
                is ChatEvent.Tool -> {
                    flushReply()
                    if (tools.isEmpty()) toolsKey = "t${e.seq}"
                    val done = toolDone[e.id]
                    tools += ToolCall(e.id, e.name, e.summary, done != null, done?.error == true, helperOf[e.id])
                }
                is ChatEvent.Permission -> {
                    flushTools(); flushReply()
                    val a = answers[e.id]
                    items += ChatItem.Permission("p${e.seq}", e.id, e.tool, e.summary, e.detail, a?.allow, a?.auto == true)
                }
                is ChatEvent.FileShared -> {
                    flushTools(); flushReply()
                    items += ChatItem.SharedFile("f${e.seq}", e.file, e.caption)
                }
                is ChatEvent.TurnEnd -> {
                    flushTools(); flushReply()
                    if (!e.woke) open = maxOf(0, open - 1)  // a woke turn closes no message of ours
                    if (!e.ok) items += ChatItem.Ended("e${e.seq}", e.interrupted, e.error)
                }
                // Only a finished compaction is worth a line; running and failed ones change nothing the user sees.
                is ChatEvent.Compacted -> if (e.state == "done") {
                    flushTools(); flushReply()
                    items += ChatItem.Compacted("c${e.seq}", e.before, e.after)
                }
                is ChatEvent.ModeChanged -> PermissionMode.fromWire(e.mode)?.let { m ->
                    flushTools(); flushReply()
                    items += ChatItem.ModeChange("m${e.seq}", m, PermissionMode.fromWire(e.requested))
                }
                is ChatEvent.ToolDone, is ChatEvent.PermissionAnswer, is ChatEvent.Status, is ChatEvent.Reaction,
                is ChatEvent.Helper, is ChatEvent.Unknown -> Unit
            }
        }
        flushTools()
        flushReply()
        if (partial != null && partial.text.isNotBlank()) {
            items += ChatItem.Reply("partial", SpokenText.display(partial.text), null, voiceTurn)
        }
        for (m in outgoing) {
            if (m.id in confirmed) continue
            items += ChatItem.Message("o${m.id}", m.text, m.voice, m.files, pending = !m.failed, failed = m.failed,
                failReason = m.failReason)
        }
        val openPermission = items.lastOrNull { it is ChatItem.Permission && it.open } as ChatItem.Permission?
        val mode = events.lastOrNull { it is ChatEvent.ModeChanged && PermissionMode.fromWire(it.mode) != null }
            ?.let { PermissionMode.fromWire((it as ChatEvent.ModeChanged).mode) }
        return ChatView(items, mode, open > 0 || outgoing.any { !it.failed && it.id !in confirmed }, openPermission,
            helpers)
    }
}

/**
 * A long message of the user's own (a pasted log) shows folded: the first lines, then "Show all". The whole text is
 * kept and sent as it is; only the bubble is shorter, so what follows it ("Not sent" and why) stays on screen.
 */
object LongMessage {
    const val MAX_LINES = 12
    const val MAX_CHARS = 600

    /** The folded text, or null when [text] is short enough to show whole. */
    fun preview(text: String): String? {
        val lines = text.trimEnd().lines()
        if (lines.size <= MAX_LINES && text.length <= MAX_CHARS) return null
        return lines.take(MAX_LINES).joinToString("\n").take(MAX_CHARS).trimEnd() + "…"
    }

    /** "Show all (500 lines)" or, for one long line, "Show all (4,800 characters)". */
    fun showAllLabel(text: String): String {
        val lines = text.trimEnd().lines().size
        return if (lines > MAX_LINES) "Show all ($lines lines)" else "Show all (${"%,d".format(java.util.Locale.ROOT, text.length)} characters)"
    }
}
