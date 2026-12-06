package com.lilayam.dellservertools.core.claude

import org.json.JSONObject

/** A memory's kind, as the agent stores it (API.md, Memory). */
enum class MemoryType(val wire: String, val label: String) {
    USER("user", "About you"),
    FEEDBACK("feedback", "Feedback"),
    PROJECT("project", "Project"),
    REFERENCE("reference", "Reference"),
    ;

    companion object {
        fun of(wire: String): MemoryType = entries.firstOrNull { it.wire == wire } ?: REFERENCE
    }
}

/** One memory; [body] is only there once it was read, added or edited. */
data class ClaudeMemory(
    val name: String,
    val description: String,
    val type: MemoryType,
    val size: Long,
    /** Epoch seconds. */
    val updated: Long,
    val body: String? = null,
)

/** What gets sent to add or replace a memory. */
data class MemoryDraft(val name: String, val description: String, val type: MemoryType, val body: String)

/** The agent's limits (API.md), checked on the phone first so the user gets a plain message. */
object MemoryRules {
    const val NAME_MAX = 60
    const val DESCRIPTION_MAX = 240
    const val BODY_MAX_BYTES = 16 * 1024
    const val MAX_MEMORIES = 500

    private val NAME = Regex("[a-z0-9]+(-[a-z0-9]+)*")

    /** Why [name] isn't a valid memory name (a kebab-case slug of at most 60 characters), or null when it is. */
    fun nameError(name: String): String? = when {
        name.isEmpty() -> "Give the memory a name."
        name.length > NAME_MAX -> "The name can be at most $NAME_MAX characters."
        !NAME.matches(name) -> "Use lowercase letters and digits, joined by single dashes (like tea-preference)."
        else -> null
    }

    /** The description is one line: whitespace (newlines too) collapses to single spaces. */
    fun collapse(description: String): String = description.trim().replace(Regex("\\s+"), " ")

    fun descriptionError(description: String): String? {
        val d = collapse(description)
        return when {
            d.isEmpty() -> "Give the memory a one-line description."
            d.length > DESCRIPTION_MAX -> "The description can be at most $DESCRIPTION_MAX characters."
            else -> null
        }
    }

    fun bodyError(body: String): String? =
        if (body.toByteArray(Charsets.UTF_8).size > BODY_MAX_BYTES) "The text can be at most 16 KiB." else null

    /** The first problem with [d], or null when the agent will accept it. */
    fun error(d: MemoryDraft): String? = nameError(d.name) ?: descriptionError(d.description) ?: bodyError(d.body)

    /** A name made from free text: lowercase words joined by dashes, cut at a word boundary under the limit. */
    fun slug(text: String, fallback: String = "note"): String {
        val words = Regex("[a-z0-9]+").findAll(text.lowercase()).map { it.value }.toList()
        val out = StringBuilder()
        for (w in words) {
            val next = if (out.isEmpty()) w else "$out-$w"
            if (next.length > NAME_MAX) {
                if (out.isEmpty()) out.append(w.take(NAME_MAX))
                break
            }
            out.clear()
            out.append(next)
        }
        return out.toString().ifEmpty { fallback }
    }

    /** [base], or [base]-2, -3, … when taken; the suffix still fits the length limit. */
    fun unique(base: String, taken: Set<String>): String {
        if (base !in taken) return base
        var n = 2
        while (true) {
            val suffix = "-$n"
            val candidate = base.take(NAME_MAX - suffix.length).trimEnd('-') + suffix
            if (candidate !in taken) return candidate
            n++
        }
    }
}

/** Searching the memory list: every word must appear in the name, description or type. */
object MemoryFilter {
    fun apply(all: List<ClaudeMemory>, query: String): List<ClaudeMemory> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return all
        return all.filter { m ->
            val hay = "${m.name} ${m.description} ${m.type.wire} ${m.type.label}".lowercase()
            words.all { it in hay }
        }
    }
}

/** Quick capture: turns a bit of text (typed, or shared from another app) into a memory. */
object MemoryCapture {
    /** [subject] (a share's title) leads the description when there is one. Null when there is nothing to save. */
    fun draft(text: String, subject: String? = null, taken: Set<String> = emptySet()): MemoryDraft? {
        val body = text.trim()
        if (body.isEmpty()) return null
        val firstLine = body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        val headline = subject?.let { MemoryRules.collapse(it) }?.takeIf { it.isNotEmpty() } ?: firstLine
        val description = MemoryRules.collapse(headline).let {
            if (it.length > MemoryRules.DESCRIPTION_MAX) it.take(MemoryRules.DESCRIPTION_MAX - 1).trimEnd() + "…" else it
        }
        val name = MemoryRules.unique(MemoryRules.slug(headline.ifEmpty { body }), taken)
        return MemoryDraft(name, description, MemoryType.REFERENCE, body)
    }
}

/** Plain messages for the memory calls' errors (409 `exists`, 404 `unknown_memory`, …). */
object MemoryErrors {
    fun describe(e: ClaudeApiException): String = when (e.code) {
        "exists" -> "A memory with that name already exists. Pick another name, or open it to edit it."
        "unknown_memory" -> "That memory is gone (deleted on another device?). Refresh the list."
        "too_many" -> "The PC already holds ${MemoryRules.MAX_MEMORIES} memories. Delete some first."
        "too_large" -> "That text is too large for a memory (16 KiB at most)."
        "not_found" -> "This PC's agent has no memory yet. Update the agent (Control Deck, Check for agent update)."
        "bad_request" -> "The PC refused it: ${e.message}"
        else -> e.userMessage()
    }
}

object ClaudeMemoryJson {
    fun memory(o: JSONObject) = ClaudeMemory(
        name = o.optString("name"),
        description = o.optString("description"),
        type = MemoryType.of(o.optString("type")),
        size = o.optLong("size"),
        updated = o.optLong("updated"),
        body = if (o.has("body") && !o.isNull("body")) o.optString("body") else null,
    )

    fun list(o: JSONObject): List<ClaudeMemory> {
        val a = o.optJSONArray("memories") ?: return emptyList()
        return (0 until a.length()).map { memory(a.getJSONObject(it)) }
    }

    fun draft(d: MemoryDraft): JSONObject = JSONObject().put("name", d.name)
        .put("description", MemoryRules.collapse(d.description)).put("type", d.type.wire).put("body", d.body)
}

/**
 * Saves [text] as a new memory and returns it. The name comes from the text and is made unique against the PC's list;
 * a 409 from a racing writer is retried with the list read again.
 */
fun ClaudeHostClient.remember(text: String, subject: String? = null): ClaudeMemory {
    var last: ClaudeApiException? = null
    repeat(3) {
        val draft = MemoryCapture.draft(text, subject, memories().map { it.name }.toSet())
            ?: throw IllegalArgumentException("Nothing to remember.")
        MemoryRules.error(draft)?.let { throw IllegalArgumentException(it) }
        try {
            return addMemory(draft)
        } catch (e: ClaudeApiException) {
            if (e.code != "exists") throw e
            last = e
        }
    }
    throw last!!
}
