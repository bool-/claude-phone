package lol.fucking.phone.brain

import kotlinx.coroutines.flow.Flow
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.settings.Prefs

/**
 * The seam between the conversation loop and whoever serves the model. Everything that crosses it
 * is a neutral type defined in this file, so an OpenRouter (or any other) provider can be added
 * inside `brain/` without touching [ClaudeConversation]'s logic.
 *
 * A provider streams exactly one model response per [streamTurn] call: zero or more text/server-tool
 * events, then exactly one [ProviderEvent.Completed]. Failures are thrown as [ProviderException].
 * The returned flow must stop network work promptly when its collector is cancelled.
 */
interface ModelProvider {
    fun streamTurn(request: TurnRequest): Flow<ProviderEvent>

    /**
     * Load [request]'s stable prefix (tools + system) into the provider's prompt cache without
     * generating anything, so the real first turn of a session starts faster. Best effort: never
     * throws. Providers without prompt caching leave this as a no-op.
     */
    suspend fun prewarm(request: TurnRequest) {}
}

/** Picks the provider for the current settings. New providers get wired in here. */
object ModelProviders {
    fun create(prefs: Prefs): ModelProvider = AnthropicProvider(prefs)
}

enum class Effort { LOW, MEDIUM, HIGH }

/** One request for one model response. */
data class TurnRequest(
    val model: String,
    /** Stable for the whole session (it is the cached prefix). Volatile context goes in user messages. */
    val system: String,
    val messages: List<ChatMessage>,
    /** Client-executed tools, in a stable order. */
    val tools: List<ToolSpec>,
    val maxTokens: Int,
    val effort: Effort,
    /** Offer the provider's server-side web search, if the provider supports it for [model]. */
    val webSearch: Boolean = false,
    /**
     * Surface the model's short notes between tool calls ([ProviderEvent.ProgressUpdate]), if the
     * provider can for [model] (Anthropic: Opus 5.5-class progress-update thinking blocks).
     */
    val progressUpdates: Boolean = false,
)

/** Neutral conversation history. */
sealed interface ChatMessage {
    data class User(val parts: List<UserPart>) : ChatMessage

    /**
     * A model reply. [text] and [toolCalls] are the portable view every provider can rebuild.
     * [native] is the provider's own lossless copy (thinking blocks, signatures, server-tool blocks,
     * citations); a provider replays it when [NativeContent.key] names its own provider (any model:
     * Anthropic models read each other's thinking) and falls back to the portable view otherwise.
     * [text] is the reply's text blocks joined as written (no separator between adjacent pieces).
     */
    data class Assistant(
        val text: String,
        val toolCalls: List<ToolCall> = emptyList(),
        val native: NativeContent? = null,
    ) : ChatMessage
}

sealed interface UserPart {
    data class Text(val text: String) : UserPart
    data class ToolResultPart(
        val callId: String,
        val content: String,
        val isError: Boolean = false,
        /** JPEG shown to the model alongside [content]. */
        val imageJpeg: ByteArray? = null,
    ) : UserPart
}

data class ToolCall(val id: String, val name: String, val inputJson: String)

/** Opaque provider-specific content. [key] identifies provider + model, e.g. "anthropic:claude-haiku-5-5". */
data class NativeContent(val key: String, val blocks: List<Any>)

enum class StopKind { EndTurn, ToolUse, MaxTokens, Refusal, PauseTurn, Other }

sealed interface ProviderEvent {
    /** A piece of reply text, in order. Adjacent deltas (even across text blocks) are one passage. */
    data class TextDelta(val text: String) : ProviderEvent

    /**
     * Text paused for something that takes time (thinking, a server tool such as web search, a client
     * tool call): speak what is buffered now, so a lead-in ("Let me check your calendar.") plays while
     * the tool input streams and the tool runs. NOT sent between adjacent text blocks (citations split
     * one sentence into several) or at the end of the message ([Completed] implies it).
     */
    data object TextEnd : ProviderEvent

    /**
     * A short note the model wrote for the user between steps ("Checking the forecast for Saturday"),
     * delivered outside the reply text (Anthropic: a progress-update thinking block). Already complete;
     * the provider's native content keeps the original block for replay.
     */
    data class ProgressUpdate(val text: String) : ProviderEvent

    /** A server-executed tool (e.g. web search) started or finished. Purely informational. */
    data class ServerToolStarted(val name: String, val chip: String) : ProviderEvent
    data class ServerToolFinished(val name: String, val chip: String, val isError: Boolean) : ProviderEvent

    /** The response is complete. Always the last event. */
    data class Completed(val message: ChatMessage.Assistant, val stop: StopKind) : ProviderEvent
}

enum class ProviderErrorKind { MissingKey, Auth, Billing, RateLimit, Overloaded, Network, ModelNotFound, BadRequest, Other }

/** A provider failure. [spoken] is a short sentence safe to say out loud. */
class ProviderException(
    val kind: ProviderErrorKind,
    val spoken: String,
    cause: Throwable? = null,
) : Exception(spoken, cause)
