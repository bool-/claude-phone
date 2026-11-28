package lol.fucking.phone.voice

/** Checks on what the recognizer heard. */
internal object Utterance {
    /** Words a request never ends on: articles, connectives, possessives, fillers ("give me the", "I said"). */
    private val DANGLING = setOf(
        // Not "for"/"from"/"about"/"like": "Who is it for?", "Where's it from?", "What's it like?" are whole.
        "the", "a", "an", "to", "and", "or", "but", "of", "with", "my", "your", "his",
        "her", "their", "our", "i", "said", "so", "because", "if", "than", "fucking", "fuckin", "um", "uh",
        // Helper verbs left hanging ("What time does", "...needs to be"). Not "do"
        // ("What should I do?") or "am" ("Where am I?" ends on "i" anyway).
        "does", "did", "is", "are", "was", "were", "be", "been", "can", "could", "should", "would", "will",
        "has", "have", "had", "whether", "while", "into", "onto",
    )

    /** "...on a 2012" / "...the 4": an article then a bare number is a noun still coming ("a 2012 Corolla"). */
    private val ARTICLE_NUMBER = Regex("(?:^| )(?:a|an|the) \\d+$")
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}' ]+")
    private val SPACES = Regex("\\s+")

    /**
     * True when an utterance plainly stops mid-sentence ("Turn off the", "...give me the", "I said").
     * The recognizer ends a turn after about a second of quiet, so a pause mid-thought cuts the user off.
     */
    fun looksUnfinished(text: String): Boolean {
        val norm = text.lowercase().replace('’', '\'').replace(NOT_WORD, " ").trim()
        val words = norm.split(SPACES)
        return words.isNotEmpty() && (words.last() in DANGLING || ARTICLE_NUMBER.containsMatchIn(norm))
    }
}
