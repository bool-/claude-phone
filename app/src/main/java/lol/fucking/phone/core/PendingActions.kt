package lol.fucking.phone.core

/**
 * Something other than a text or photo that waits for a yes and has a card with a button: a notification
 * reply, a call to a number that isn't in the contacts, a link that could carry data out. [Approvals]
 * holds it; [Held.run] does exactly what was shown, whether the yes was spoken or tapped.
 */
object PendingActions {
    /** [key] says exactly what would be done (the number, the address, the chat and text). */
    class Held(val key: String, val run: suspend () -> ToolResult)

    fun hold(key: String, verbs: List<String>, run: suspend () -> ToolResult) =
        Approvals.ask(Held(key, run), verbs)

    /** Takes the action with this [key], only after a spoken yes. */
    fun takeApproved(key: String): Held? = Approvals.takeApproved { (it as? Held)?.takeIf { h -> h.key == key } }

    /** Takes the action shown on a card when its button is tapped. */
    fun takeTapped(key: String): Held? = Approvals.takeTapped { (it as? Held)?.takeIf { h -> h.key == key } }
}
