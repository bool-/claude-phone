package lol.fucking.phone.core

/**
 * A photo drafted to send but not yet sent. It only goes to Messages after the user says yes in a
 * later turn (or taps Send on the card). Same turn counter as texts; expires after two minutes.
 */
object PendingPhotos {
    data class Draft(val number: String, val short: String, val spoken: String, val uri: String, val turn: Long, val at: Long)

    private const val LIFETIME_MS = 120_000L

    @Volatile private var draft: Draft? = null

    fun draft(number: String, short: String, spoken: String, uri: String) {
        draft = Draft(number, short, spoken, uri, PendingTexts.turn, System.currentTimeMillis())
    }

    fun current(): Draft? = draft?.takeIf { System.currentTimeMillis() - it.at < LIFETIME_MS }

    fun take(number: String, uri: String): Draft? = current()?.takeIf { it.number == number && it.uri == uri }

    fun answeredSince(d: Draft): Boolean = PendingTexts.turn > d.turn

    fun clear() {
        draft = null
    }
}
