package com.lilayam.dellservertools.core.voice

/**
 * Which words count as what the user said, when the recognizer's final result and its last partial disagree.
 *
 * The final pass can rewrite the whole utterance: seen on a phone, partials "big", "big benefits", then the final
 * "pictures". The user watched the partials and had no chance to catch that. So a final result (or one of its
 * alternatives) is taken only when it agrees with the partial they saw: at least half the partial's words are in it.
 * It may still correct a word or add the last ones ("hello can you" -> "Hello, can you hear me?"); it may not
 * replace the sentence.
 */
object Transcript {
    /** The text to send: from [finals] (the recognizer's alternatives, best first) or else [lastPartial]. */
    fun pick(lastPartial: String, finals: List<String>): String {
        val partial = lastPartial.trim()
        val candidates = finals.map { it.trim() }.filter { it.isNotEmpty() }
        if (partial.isEmpty()) return candidates.firstOrNull().orEmpty()
        return candidates.firstOrNull { agrees(partial, it) } ?: partial
    }

    /** Whether [final] keeps at least half of [partial]'s words (case and punctuation ignored). */
    fun agrees(partial: String, final: String): Boolean {
        val p = words(partial)
        if (p.isEmpty()) return true
        val f = words(final).toHashSet()
        return p.count { it in f } * 2 >= p.size
    }

    private fun words(text: String): List<String> =
        text.lowercase().replace('’', '\'').split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotEmpty() }
}
