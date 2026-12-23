package lol.fucking.phone.core

import android.content.Context
import lol.fucking.phone.shell.ShellBridge
import org.json.JSONObject

/** A tool Claude can call. [inputSchema] is a JSON Schema object, as a JSON string. */
data class ToolSpec(
    val name: String,
    val description: String,
    val inputSchema: String,
)

/** What a tool hands back to Claude, plus a short on-screen status line ("Calling Mike"). */
data class ToolResult(
    val text: String,
    val isError: Boolean = false,
    val chip: String? = null,
    /** Optional JPEG the model should see with [text] (a screenshot). */
    val imageJpeg: ByteArray? = null,
    /**
     * The whole spoken reply, for simple commands ("Playing Dreams by Fleetwood Mac."). When every
     * tool in a round sets it and none failed, the turn speaks it and ends without another model
     * round, which saves most of a second.
     */
    val spoken: String? = null,
    /** A rich result card the takeover screen draws under the reply (what's hard to say aloud). */
    val card: RichCard? = null,
)

/**
 * Structured results drawn on the card, Gemini-style. They add what speech can't (a live countdown,
 * album art, hourly numbers) and carry working buttons; they never repeat the spoken sentence.
 */
sealed interface RichCard {
    /** A Clock timer. [endsAtMs] is wall-clock time it rings; [remainingMs] used while paused. */
    data class Timer(val label: String?, val endsAtMs: Long, val totalMs: Long, val running: Boolean, val remainingMs: Long) : RichCard
    data class Music(val title: String, val artist: String?, val album: String?, val artUrl: String?, val source: String) : RichCard
    data class Weather(
        val place: String, val day: String, val condition: String, val high: Int?, val low: Int?,
        val now: Int?, val rainChance: Int?, val hours: List<Hour>,
    ) : RichCard {
        data class Hour(val label: String, val temp: Int, val rainChance: Int?)
    }
    data class Events(val day: String, val items: List<Item>) : RichCard {
        data class Item(val time: String, val title: String, val detail: String?)
    }
    data class Alarm(val atMs: Long, val label: String?) : RichCard
    data class Message(val to: String, val body: String, val via: String?) : RichCard
    /** A text waiting for a yes: Send and Cancel on the card. */
    data class MessageDraft(val to: String, val body: String) : RichCard
    /** Photo thumbnails (content URIs); tapping one opens it. */
    data class Photos(val uris: List<String>) : RichCard
    /** A photo waiting for a yes: Send and Cancel on the card. */
    data class PhotoDraft(val to: String, val uri: String) : RichCard
    /**
     * Anything else waiting for a yes (a reply, a call to a bare number, a long link). [body] is exactly
     * what would go out or open, in full; [button] does it. [key] finds the held action (PendingActions).
     */
    data class Confirm(val key: String, val title: String, val body: String, val button: String) : RichCard
    /** "What did I miss": people first, then a count of app notifications. */
    data class Notifications(val items: List<Item>, val otherCount: Int) : RichCard {
        data class Item(val app: String, val who: String?, val text: String, val ago: String, val key: String, val needsYou: Boolean)
    }
}

interface ToolContext {
    val context: Context
    val shell: ShellBridge
    fun isLocked(): Boolean
    /** Asks the user to unlock (KeyguardManager.requestDismissKeyguard). True if now unlocked. */
    suspend fun requestUnlock(): Boolean
}

/**
 * What a tool may do while the phone is locked, following Google's lock screen settings. When the
 * matching setting is off (or for [UNLOCK]), the user is asked to unlock first.
 */
enum class LockAccess {
    /** Always works locked: timers, alarms, media, weather, flashlight, volume... */
    OPEN,
    /** Calls and texts (and the contact lookup they need): "Calls and texts without unlocking". */
    MESSAGING,
    /** Reads or changes personal content: "Personal results without unlocking". */
    PERSONAL,
    /** Can't work on the lock screen at all (opens an app, looks at the screen). */
    UNLOCK,
}

interface PhoneTool {
    val spec: ToolSpec
    val lockAccess: LockAccess get() = LockAccess.OPEN
    /** Short status shown while running, e.g. "Calling Mike…". May use the input. */
    fun chipFor(input: JSONObject): String = spec.name.replace('_', ' ')
    suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult
}

/** Events a conversation turn emits, in order. */
sealed interface BrainEvent {
    data class TextDelta(val text: String) : BrainEvent
    /** A complete sentence of the reply, clean for speech (no markdown). */
    data class Sentence(val text: String) : BrainEvent
    data class ToolStarted(val name: String, val chip: String) : BrainEvent
    data class ToolFinished(val name: String, val chip: String, val isError: Boolean, val card: RichCard? = null) : BrainEvent
    /** The fast model handed this turn to the smart model. */
    data class Escalated(val reason: String) : BrainEvent
    data class TurnDone(val expectsReply: Boolean) : BrainEvent
    data class Failed(val message: String) : BrainEvent
}

enum class SessionPhase { Starting, Listening, Thinking, Acting, Speaking, AwaitingUnlock, Error, Closing }

data class Chip(val text: String, val done: Boolean = false, val isError: Boolean = false)

/** Everything the takeover screen renders. */
data class SessionState(
    val phase: SessionPhase = SessionPhase.Starting,
    /** Live partial transcript while listening. */
    val partial: String = "",
    /** Final user utterance for the current turn. */
    val userText: String = "",
    /** Claude's reply text so far for the current turn. */
    val reply: String = "",
    val chips: List<Chip> = emptyList(),
    /** Rich result cards for this turn, newest last. */
    val cards: List<RichCard> = emptyList(),
    /** Mic input level 0..1 for the listening animation. */
    val level: Float = 0f,
    val escalated: Boolean = false,
    val expectsReply: Boolean = false,
    val error: String? = null,
)
