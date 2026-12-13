package com.sanya.assistant

/**
 * Heard: the first cleaning of what she heard, so every feature sees the same words.
 *
 *   your fillers            "open youtube da"      -> "open youtube"
 *   your word swaps         "thira youtube"        -> "open youtube"
 *   Tanglish word order     "youtube open pannu"   -> "open youtube"
 *
 * The words of a message, and teaching sentences, are kept exactly as you said them.
 * The three-argument clean() has no Android calls, so it can be unit-tested.
 */
object Heard {

    // Cleaning these would change what you are teaching her ("ignore the word da").
    private val TEACHING = Regex(
        """^(?:when i say|if i say|whenever i say|ignore|forget|nickname|set nickname|give nickname|add nickname|another nickname|that means|it means|this means|i meant|reply|respond|answer to)\b""",
        RegexOption.IGNORE_CASE
    )

    // Everything after this is the message itself.
    private val BODY = Regex(
        """\b(?:saying|that says|say)\b|\btell\b.*?\bthat\b""",
        RegexOption.IGNORE_CASE
    )

    private val TAN_ORDER = Regex(
        """^(.+?)\s+(?:ku\s+)?(open|call|search|play)\s+(?:pannu|pannunga|pannungal|seiyu)$""",
        RegexOption.IGNORE_CASE
    )
    private val TAN_PODU = Regex("""^(.+?)\s+(?:podu|poduga|poodu)$""", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("""\s+""")

    fun clean(raw: String): String = clean(raw, Brain.words("filler"), Brain.map("word"))

    fun clean(raw: String, fillers: List<String>, swaps: Map<String, String>): String {

        val text = raw.trim()
        if (text.isEmpty() || TEACHING.containsMatchIn(text)) return text

        val cut = BODY.find(text)?.let { it.range.last + 1 } ?: text.length
        var head = text.substring(0, cut)
        val body = text.substring(cut).trim()

        for (f in fillers) head = replaceWord(head, f, " ")
        for ((from, to) in swaps) head = replaceWord(head, from, to)

        head = head.replace(SPACES, " ").trim()

        if (body.isNotEmpty()) return "$head $body".trim()

        TAN_ORDER.matchEntire(head)?.let {
            head = it.groupValues[2].lowercase() + " " + it.groupValues[1]
        }
        TAN_PODU.matchEntire(head)?.let {
            head = "play " + it.groupValues[1]
        }

        // Never clean a sentence away to nothing.
        return head.ifEmpty { text }
    }

    // Whole words only, in any script (so "da" never touches "data").
    private fun replaceWord(text: String, word: String, with: String): String {

        if (word.isEmpty()) return text

        val rx = Regex(
            """(?<![\p{L}\p{M}\p{N}])""" + Regex.escape(word) + """(?![\p{L}\p{M}\p{N}])""",
            RegexOption.IGNORE_CASE
        )

        return rx.replace(text) { with }
    }
}
