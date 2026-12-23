package lol.fucking.phone.core

/**
 * A text Claude has drafted but not sent. It can only go out after the user's next words are a plain yes
 * (or they tap Send on its card); see [Approvals], which holds it.
 */
object PendingTexts {
    data class Draft(val number: String, val short: String, val spoken: String, val body: String)

    fun draft(number: String, short: String, spoken: String, body: String) =
        Approvals.ask(Draft(number, short, spoken, body), listOf("send", "text"))

    /** True while a draft with this number and exact text is waiting (answered or not). */
    fun isWaiting(number: String, body: String): Boolean =
        (Approvals.current() as? Draft)?.let { it.number == number && it.body == body } == true

    /** Takes the draft to send it, only for this number and exact text and only after a spoken yes. */
    fun takeApproved(number: String, body: String): Draft? =
        Approvals.takeApproved { d -> (d as? Draft)?.takeIf { it.number == number && it.body == body } }

    /** Takes the draft shown on a card (which knows only the short name) when its Send is tapped. */
    fun takeTapped(short: String, body: String): Draft? =
        Approvals.takeTapped { d -> (d as? Draft)?.takeIf { it.short == short && it.body == body } }
}
