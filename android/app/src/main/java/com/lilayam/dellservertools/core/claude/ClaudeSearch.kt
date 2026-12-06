package com.lilayam.dellservertools.core.claude

import org.json.JSONObject

/** A conversation with a hit: open it with [folder] and [session] (API.md, Search). */
data class ChatHit(val folder: String, val session: String, val title: String, val updated: Long, val snippets: List<String>)

/** A memory note with a hit: open it in Memory by [name]. */
data class NoteHit(val name: String, val description: String, val type: MemoryType, val updated: Long, val snippet: String)

/** The agent's answer; [partial] means a bound (see [reason]) cut the scan short, so more hits may exist. */
data class SearchResults(
    val chats: List<ChatHit>,
    val notes: List<NoteHit>,
    val partial: Boolean,
    val reason: String?,
) {
    val isEmpty: Boolean get() = chats.isEmpty() && notes.isEmpty()

    /** The notice under the results when the scan stopped early, else null. */
    fun partialNotice(): String? = if (!partial) null else when (reason) {
        "time" -> "Search stopped after a few seconds, so some conversations were not checked."
        "bytes" -> "Search stopped after reading a lot of history, so older conversations were not checked."
        "files" -> "Only the newest conversations were checked."
        "results" -> "Showing the first matches only; narrow the search to see others."
        else -> "The search was cut short, so some matches may be missing."
    }
}

object SearchRules {
    const val QUERY_MIN = 2
    const val QUERY_MAX = 100

    /** The query as sent: whitespace collapsed. Null when the agent would refuse it (too short or too long). */
    fun clean(q: String): String? {
        val c = q.trim().replace(Regex("\\s+"), " ")
        return if (c.length in QUERY_MIN..QUERY_MAX) c else null
    }
}

object ClaudeSearchJson {
    fun results(o: JSONObject): SearchResults {
        val chats = o.optJSONArray("chats")
        val notes = o.optJSONArray("notes")
        return SearchResults(
            chats = List(chats?.length() ?: 0) { i ->
                val c = chats!!.getJSONObject(i)
                val sn = c.optJSONArray("snippets")
                ChatHit(
                    c.getString("folder"), c.getString("session"), c.optString("title"), c.optLong("updated"),
                    List(sn?.length() ?: 0) { sn!!.getString(it) },
                )
            },
            notes = List(notes?.length() ?: 0) { i ->
                val n = notes!!.getJSONObject(i)
                NoteHit(n.getString("name"), n.optString("description"), MemoryType.of(n.optString("type")),
                    n.optLong("updated"), n.optString("snippet"))
            },
            partial = o.optBoolean("partial"),
            reason = if (o.isNull("reason")) null else o.optString("reason"),
        )
    }
}
