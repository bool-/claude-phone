package lol.fucking.phone.core

/**
 * A photo drafted to send but not yet sent. It only goes to Messages after the user's next words are a
 * plain yes (or they tap Send on the card); see [Approvals], which holds it.
 */
object PendingPhotos {
    data class Draft(val number: String, val short: String, val spoken: String, val uri: String)

    fun draft(number: String, short: String, spoken: String, uri: String) =
        Approvals.ask(Draft(number, short, spoken, uri), listOf("send"))

    /** True while a draft with this number and these photos is waiting (answered or not). */
    fun isWaiting(number: String, uri: String): Boolean =
        (Approvals.current() as? Draft)?.let { it.number == number && it.uri == uri } == true

    /** Takes the draft to send it, only for this number and these photos and only after a spoken yes. */
    fun takeApproved(number: String, uri: String): Draft? =
        Approvals.takeApproved { d -> (d as? Draft)?.takeIf { it.number == number && it.uri == uri } }

    /** Takes the draft shown on a card (which knows only the short name) when its Send is tapped. */
    fun takeTapped(short: String, uri: String): Draft? =
        Approvals.takeTapped { d -> (d as? Draft)?.takeIf { it.short == short && it.uri == uri } }
}
