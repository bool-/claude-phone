package lol.fucking.phone.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Draft card events. A tap on Send or Cancel ends the session, so the mic doesn't stay open waiting
 * for a spoken yes the user already gave with a tap. A spoken "no" cancels the waiting draft, and the
 * card shows it.
 */
object DraftEvents {
    private val _handled = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val handled: SharedFlow<Unit> = _handled

    /** Bumped each time a draft is cancelled by voice; draft cards watch it to show "Cancelled". */
    private val _voiceCancels = MutableStateFlow(0)
    val voiceCancels: StateFlow<Int> = _voiceCancels

    fun tapped() {
        // The send itself logs text_sent / photo_sent with its route; a tap with no send after it was Cancel.
        ConvLog.event("card_tap")
        _handled.tryEmit(Unit)
    }

    fun cancelledByVoice() {
        _voiceCancels.value = _voiceCancels.value + 1
    }
}

/** Short replies to "Send it?". */
object DraftReplies {
    private val PLAIN_NO = Regex(
        "(no|nope|nah|no thanks|no thank you|cancel|cancel it|cancel that|never ?mind|nevermind|" +
            "don't send( it| that)?|do not send( it| that)?|forget it|don't|stop)"
    )
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}' ]+")
    private val SPACES = Regex("\\s+")

    /**
     * True for a plain "no" to a waiting draft ("No.", "Nope", "Cancel it", "Never mind"). A correction
     * ("No, make it say ten") is not a plain no: it goes to the model to redraft.
     */
    fun isPlainNo(text: String): Boolean {
        val norm = text.lowercase().replace('’', '\'').replace(NOT_WORD, " ").replace(SPACES, " ").trim()
        return PLAIN_NO.matches(norm)
    }
}
