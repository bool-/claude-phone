package lol.fucking.phone.core

/**
 * A text Claude has drafted but not sent. It can only go out after the user says yes in a later turn
 * (or taps Send on its card). Enforced here in code, not only by the prompt: a draft expires, and a
 * new request replaces it.
 */
object PendingTexts {
    data class Draft(val number: String, val short: String, val spoken: String, val body: String, val turn: Long, val at: Long)

    private const val LIFETIME_MS = 120_000L

    /** Counts user turns; a yes has to arrive in a turn after the draft was made. */
    @Volatile var turn: Long = 0

    @Volatile private var draft: Draft? = null

    fun draft(number: String, short: String, spoken: String, body: String) {
        draft = Draft(number, short, spoken, body, turn, System.currentTimeMillis())
    }

    /** The waiting draft, if it hasn't expired. */
    fun current(): Draft? = draft?.takeIf { System.currentTimeMillis() - it.at < LIFETIME_MS }

    /** The waiting draft, only when it's for this number and exact text. */
    fun take(number: String, body: String): Draft? = current()?.takeIf { it.number == number && it.body == body }

    /** True once the user has spoken again since the draft was made. */
    fun answeredSince(d: Draft): Boolean = turn > d.turn

    fun clear() {
        draft = null
    }
}
