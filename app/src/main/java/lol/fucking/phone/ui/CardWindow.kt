package lol.fucking.phone.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lets a tool hide the Claude card for a moment (for a screenshot of what's under it). The live
 * TakeoverActivity registers itself; with no card up, hiding is a no-op.
 */
object CardWindow {
    @Volatile private var hider: ((Boolean, () -> Unit) -> Unit)? = null

    fun attach(h: (hidden: Boolean, done: () -> Unit) -> Unit) { hider = h }
    fun detach(h: (Boolean, () -> Unit) -> Unit) { if (hider === h) hider = null }

    /** Hides (or shows) the card; returns once the change has been applied on the UI thread. */
    suspend fun setHidden(hidden: Boolean) {
        val h = hider ?: return
        val applied = CompletableDeferred<Unit>()
        h(hidden) { applied.complete(Unit) }
        withTimeoutOrNull(500) { applied.await() }
    }
}
