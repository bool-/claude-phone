package lol.fucking.phone.voice

/** Checks on what the recognizer heard. */
internal object Utterance {
    /** Words a request never ends on: articles, connectives, possessives, fillers ("give me the", "I said"). */
    private val DANGLING = setOf(
        // Not "for"/"from"/"about"/"like": "Who is it for?", "Where's it from?", "What's it like?" are whole.
        "the", "a", "an", "to", "and", "or", "but", "of", "with", "my", "your", "his",
        "her", "their", "our", "i", "said", "so", "because", "if", "than", "fucking", "fuckin", "um", "uh",
    )
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}' ]+")
    private val SPACES = Regex("\\s+")

    /**
     * True when an utterance plainly stops mid-sentence ("Turn off the", "...give me the", "I said").
     * The recognizer ends a turn after about a second of quiet, so a pause mid-thought cuts the user off.
     */
    fun looksUnfinished(text: String): Boolean {
        val words = text.lowercase().replace('’', '\'').replace(NOT_WORD, " ").trim().split(SPACES)
        return words.isNotEmpty() && words.last() in DANGLING
    }
}
