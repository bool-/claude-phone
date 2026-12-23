package lol.fucking.phone.core

/**
 * The one thing waiting for the user's yes: a drafted text or photo, a notification reply, a call to a
 * bare number, a long link, or an MCP tool that deletes or sends. Enforced here in code, not only by the
 * prompt. It goes ahead only when the very next thing the user says is a plain yes
 * ([DraftReplies.isPlainYes]) or they tap its card. Anything else they say drops it, it expires after two
 * minutes, and a newer request replaces it, so a yes can only mean the last thing that was asked about.
 */
object Approvals {
    private const val LIFETIME_MS = 120_000L

    private class Waiting(val item: Any, val verbs: List<String>, val at: Long, val approved: Boolean)

    private var waiting: Waiting? = null

    /** Replaced by unit tests. */
    internal var clock: () -> Long = System::currentTimeMillis

    /** Holds [item] until the user answers. [verbs] also count as a yes to it ("call" for "Call them."). */
    @Synchronized
    fun ask(item: Any, verbs: List<String>) {
        waiting = Waiting(item, verbs, clock(), approved = false)
    }

    /** What's waiting, if it hasn't expired. */
    @Synchronized
    fun current(): Any? = live()?.item

    /** The user said [utterance]: a plain yes approves what's waiting, anything else drops it. */
    @Synchronized
    fun heard(utterance: String) {
        val w = live()
        waiting = if (w != null && DraftReplies.isPlainYes(utterance, w.verbs)) {
            Waiting(w.item, w.verbs, w.at, approved = true)
        } else null
    }

    /** Takes what's waiting, once, if the user said yes to it and [pick] recognizes it. */
    @Synchronized
    fun <T : Any> takeApproved(pick: (Any) -> T?): T? = take(needsYes = true, pick)

    /** Takes what's waiting, once, because the user tapped the button on its own card. */
    @Synchronized
    fun <T : Any> takeTapped(pick: (Any) -> T?): T? = take(needsYes = false, pick)

    @Synchronized
    fun clear() {
        waiting = null
    }

    private fun live(): Waiting? = waiting?.takeIf { clock() - it.at < LIFETIME_MS }

    private fun <T : Any> take(needsYes: Boolean, pick: (Any) -> T?): T? {
        val w = live()?.takeIf { it.approved || !needsYes } ?: return null
        return pick(w.item)?.also { waiting = null }
    }
}
