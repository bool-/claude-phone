package lol.fucking.phone.brain

import android.os.SystemClock
import android.util.Log
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonNull
import com.anthropic.core.JsonValue
import com.anthropic.core.jsonMapper
import com.anthropic.core.Timeout
import com.anthropic.core.http.StreamResponse
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.GatewayTimeoutException
import com.anthropic.errors.InternalServerException
import com.anthropic.errors.NotFoundException
import com.anthropic.errors.PaymentRequiredException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.ServiceUnavailableException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.helpers.MessageAccumulator
import com.anthropic.models.messages.InputJsonDelta
import com.anthropic.models.messages.RawContentBlockDeltaEvent
import com.anthropic.models.ErrorType
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.MessageParam
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.RawMessageStreamEvent
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.ThinkingConfigAdaptive
import com.anthropic.models.messages.Tool
import com.anthropic.models.messages.ToolResultBlockParam
import com.anthropic.models.messages.ToolUseBlockParam
import com.anthropic.models.messages.UserLocation
import com.anthropic.models.messages.WebSearchTool20260209
import java.io.IOException
import java.time.Duration
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import lol.fucking.phone.BuildConfig
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.settings.Prefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * [ModelProvider] backed by the official Anthropic Java SDK (Messages API, streaming).
 *
 * Request shape, per the SDK docs for Claude Haiku 5.5 / Opus 5.5:
 * - adaptive thinking + `output_config.effort` (no temperature, no thinking budget, no prefill);
 * - one explicit cache breakpoint on the system prompt (caches tools + system) plus top-level
 *   automatic caching for the growing conversation tail;
 * - `web_search_20260209` only for models the docs list for it (not Haiku 5.5);
 * - for [TurnRequest.progressUpdates] on Opus 5.5-class models, `thinking.display = "updates"` (beta
 *   `thinking-display-updates-2026-08-18`): the notes the model writes between tool calls come back as
 *   progress-update thinking blocks and are surfaced as [ProviderEvent.ProgressUpdate]; the blocks
 *   themselves are replayed unchanged like any thinking block.
 *
 * Replies are replayed losslessly ([NativeContent]: thinking with signatures, server-tool blocks,
 * citations) to every Anthropic model, including across the Haiku -> Opus escalation: the API
 * accepts thinking blocks from another Claude model and ignores, unbilled, the ones the target
 * can't read. The portable text + tool-call view is only for content from another provider, or for
 * a native reply that the target request can't legally carry (server-tool blocks without the web
 * search tool, thinking blocks for a model without thinking). Either way the choice depends only on
 * the history and the request, so every request stays deterministic for caching.
 */
class AnthropicProvider(private val prefs: Prefs) : ModelProvider {

    /** One try at a streaming request. Once [dead], nothing it reads reaches the flow. */
    private class Attempt {
        val dead = AtomicBoolean(false)
        val live = AtomicReference<StreamResponse<RawMessageStreamEvent>?>(null)
        /** elapsedRealtime of the last stream event, 0 until the first one. */
        val lastEventAt = AtomicLong(0L)
        @Volatile var job: Job? = null

        fun kill() {
            dead.set(true)
            live.getAndSet(null)?.let { runCatching { it.close() } }
            job?.cancel()
        }
    }

    override fun streamTurn(request: TurnRequest): Flow<ProviderEvent> = callbackFlow {
        val out: ProducerScope<ProviderEvent> = this
        val current = AtomicReference<Attempt?>(null)

        // The SDK's streaming call is blocking. It runs on a detached IO worker so that a cancel
        // completes this flow immediately; closing the live response unblocks the worker's read.
        fun launchAttempt(apiKey: String, params: MessageCreateParams): Attempt {
            val a = Attempt()
            current.set(a)
            a.job = workerScope.launch {
                try {
                    val response = clientFor(apiKey).messages().createStreaming(params)
                    a.live.set(response)
                    if (a.dead.get()) {
                        runCatching { response.close() }
                        return@launch
                    }
                    try {
                        pump(response, request, out, a.dead, a.lastEventAt)
                    } finally {
                        a.live.compareAndSet(response, null)
                        runCatching { response.close() }
                    }
                    if (!a.dead.get()) out.close()
                } catch (t: Throwable) {
                    if (!a.dead.get()) out.close(mapError(t))
                }
            }
            return a
        }

        // Stall watchdog. A request on a connection that died under us (for example a cell handoff)
        // hangs until the 60 s read timeout with nothing said, so: no first event within
        // FIRST_EVENT_MS -> drop it, rebuild the client (fresh connection pool) and send it once more;
        // a second stall, or a stream that goes quiet for STREAM_GAP_MS, fails out loud. Retrying is
        // safe because nothing has reached the flow yet and the Messages API has no side effects.
        launch {
            val apiKey = prefs.apiKey?.takeIf { it.isNotBlank() }
            if (apiKey == null) {
                out.close(ProviderException(ProviderErrorKind.MissingKey, NO_KEY_SPOKEN))
                return@launch
            }
            val params = try {
                withContext(Dispatchers.IO) { buildParams(request) }
            } catch (t: Throwable) {
                out.close(mapError(t))
                return@launch
            }
            var attempt = 1
            var a = launchAttempt(apiKey, params)
            var startedAt = SystemClock.elapsedRealtime()
            while (true) {
                delay(WATCH_TICK_MS)
                if (a.job?.isCompleted == true) return@launch
                val now = SystemClock.elapsedRealtime()
                val last = a.lastEventAt.get()
                if (last == 0L && now - startedAt >= FIRST_EVENT_MS) {
                    lol.fucking.phone.core.ConvLog.event("model_stall", "model", request.model, "attempt", attempt, "where", "first_event", "ms", now - startedAt)
                    a.kill()
                    if (attempt >= MAX_ATTEMPTS) {
                        out.close(ProviderException(ProviderErrorKind.Network, STALL_SPOKEN))
                        return@launch
                    }
                    dropClient()
                    attempt++
                    a = launchAttempt(apiKey, params)
                    startedAt = SystemClock.elapsedRealtime()
                } else if (last != 0L && now - last >= STREAM_GAP_MS) {
                    lol.fucking.phone.core.ConvLog.event("model_stall", "model", request.model, "attempt", attempt, "where", "mid_stream", "ms", now - last)
                    a.kill()
                    dropClient()
                    out.close(ProviderException(ProviderErrorKind.Network, STALL_SPOKEN))
                    return@launch
                }
            }
        }

        awaitClose { current.getAndSet(null)?.kill() }
    }.buffer(Channel.UNLIMITED)

    /**
     * Prompt-cache pre-warm: `max_tokens: 0`, non-streaming (streaming is rejected with 0), same
     * model / tools / system / thinking / effort as the real request so the rendered prefix matches.
     * The cache write lands on the system block's explicit breakpoint; the top-level automatic
     * breakpoint is left off, since it would key the entry to the placeholder message instead.
     */
    override suspend fun prewarm(request: TurnRequest) {
        val apiKey = prefs.apiKey?.takeIf { it.isNotBlank() } ?: return
        withContext(Dispatchers.IO) {
            try {
                val params = buildParams(
                    request.copy(
                        messages = listOf(ChatMessage.User(listOf(UserPart.Text("warmup")))),
                        maxTokens = 0,
                    ),
                    automaticCache = false,
                )
                val message = clientFor(apiKey).messages().create(params)
                if (BuildConfig.DEBUG) {
                    val u = message.usage()
                    Log.d(TAG, "prewarm ${request.model}: cacheWrite=${u.cacheCreationInputTokens().orElse(0)} cacheRead=${u.cacheReadInputTokens().orElse(0)}")
                }
            } catch (t: Throwable) {
                if (BuildConfig.DEBUG) Log.d(TAG, "prewarm failed: ${t.javaClass.simpleName}: ${t.message?.take(160)}")
            }
        }
    }

    // ---------------------------------------------------------------- streaming

    private fun pump(
        response: StreamResponse<RawMessageStreamEvent>,
        request: TurnRequest,
        out: ProducerScope<ProviderEvent>,
        cancelled: AtomicBoolean,
        lastEventAt: AtomicLong,
    ) {
        val accumulator = MessageAccumulator.create()
        // Text streamed since the last TextEnd. Citations split one sentence across several
        // adjacent text blocks, so a text block ending is NOT a boundary; any non-text block is
        // (thinking, a server tool, a client tool call): a lead-in before a tool is spoken while the
        // tool's input streams and the tool runs. The end of the message is implied by Completed.
        var textOpen = false
        // Progress-update thinking block being streamed: its index and text. Only read when display
        // "updates" was requested; other displays would hand us reasoning summaries instead.
        val wantUpdates = request.progressUpdates && capsFor(request.model).progressUpdates
        var thinkingIndex = -1L
        val thinkingText = StringBuilder()
        fun endThinking() {
            if (thinkingIndex < 0) return
            thinkingIndex = -1
            val note = thinkingText.toString().trim()
            thinkingText.setLength(0)
            if (note.isNotEmpty() && note != INTERRUPTED_SENTINEL) out.trySend(ProviderEvent.ProgressUpdate(note))
        }
        // Client tool calls that have streamed no input JSON yet. A call with no arguments (for example
        // listen_for_reply) can arrive with no input_json_delta at all, and MessageAccumulator then
        // throws "Missing input JSON for index N" on its content_block_stop. Feed it "{}" first.
        // Same for server tool calls (web_search on the smart model). Their real input (the search
        // query) is already in the content_block_start event, and the block is replayed in history,
        // so feed that input rather than "{}".
        val toolsWithoutInput = HashMap<Long, String>()
        for (event in response) {
            if (cancelled.get()) return
            lastEventAt.set(SystemClock.elapsedRealtime())
            event.contentBlockStart().orElse(null)?.let { start ->
                val block = start.contentBlock()
                val initial = when {
                    block.isToolUse() -> block.toolUse().orElse(null)?._input()
                    block.isServerToolUse() -> block.serverToolUse().orElse(null)?._input()
                    else -> null
                }
                if (block.isToolUse() || block.isServerToolUse()) {
                    toolsWithoutInput[start.index()] = inputJsonOf(initial)
                }
            }
            event.contentBlockDelta().orElse(null)?.let { d ->
                val json = d.delta().inputJson().orElse(null)?.partialJson()
                if (!json.isNullOrEmpty()) toolsWithoutInput.remove(d.index())
            }
            event.contentBlockStop().orElse(null)?.let { stop ->
                toolsWithoutInput.remove(stop.index())?.let { json ->
                    accumulator.accumulate(
                        RawMessageStreamEvent.ofContentBlockDelta(
                            RawContentBlockDeltaEvent.builder()
                                .index(stop.index())
                                .delta(InputJsonDelta.builder().partialJson(json).build())
                                .build()
                        )
                    )
                }
            }
            accumulator.accumulate(event)

            event.contentBlockStart().orElse(null)?.let { start ->
                val block = start.contentBlock()
                endThinking()
                if (!block.isText() && textOpen) {
                    textOpen = false
                    out.trySend(ProviderEvent.TextEnd)
                }
                if (block.isThinking() && wantUpdates) {
                    thinkingIndex = start.index()
                    block.thinking().orElse(null)?.thinking()?.let { thinkingText.append(it) }
                }
                when {
                    block.isText() -> {
                        val initial = block.text().orElse(null)?.text().orEmpty()
                        if (initial.isNotEmpty()) {
                            textOpen = true
                            out.trySend(ProviderEvent.TextDelta(initial))
                        }
                    }
                    block.isServerToolUse() -> {
                        val name = block.serverToolUse().orElse(null)?.name()?.asString() ?: "web_search"
                        out.trySend(ProviderEvent.ServerToolStarted(name, serverToolChip(name)))
                    }
                    block.isWebSearchToolResult() -> {
                        val isError = block.webSearchToolResult().orElse(null)?.content()?.isError() ?: false
                        out.trySend(ProviderEvent.ServerToolFinished("web_search", serverToolChip("web_search"), isError))
                    }
                }
            }
            event.contentBlockDelta().orElse(null)?.let { d ->
                d.delta().text().orElse(null)?.let { delta ->
                    val text = delta.text()
                    if (text.isNotEmpty()) {
                        textOpen = true
                        out.trySend(ProviderEvent.TextDelta(text))
                    }
                }
                if (d.index() == thinkingIndex) {
                    d.delta().thinking().orElse(null)?.let { thinkingText.append(it.thinking()) }
                }
            }
            event.contentBlockStop().orElse(null)?.let { stop ->
                if (stop.index() == thinkingIndex) endThinking()
            }
        }
        endThinking()
        if (cancelled.get()) return
        val message = accumulator.message()
        out.trySend(ProviderEvent.Completed(toAssistant(message, request.model), stopKind(message)))
    }

    /** A tool block's start-event input as a JSON object string, "{}" when absent or empty. */
    private fun inputJsonOf(value: com.anthropic.core.JsonValue?): String {
        if (value == null) return "{}"
        val json = runCatching<String> { com.anthropic.core.jsonMapper().writeValueAsString(value) }
            .getOrNull()?.trim()
        return if (json.isNullOrEmpty() || json == "null" || !json.startsWith("{")) "{}" else json
    }

    private fun toAssistant(message: Message, model: String): ChatMessage.Assistant {
        val blocks = message.content()
        // Adjacent text blocks are pieces of one passage (citations split sentences): join them
        // raw. Text separated by another block (a search) gets a space only if neither side has one.
        val joined = StringBuilder()
        var gap = false
        for (block in blocks) {
            val piece = block.text().orElse(null)?.text()
            if (piece == null) {
                if (joined.isNotEmpty()) gap = true
                continue
            }
            if (piece.isEmpty()) continue
            if (gap && !joined.last().isWhitespace() && !piece.first().isWhitespace()) joined.append(' ')
            gap = false
            joined.append(piece)
        }
        val text = joined.toString().trim()
        val calls = blocks.mapNotNull { it.toolUse().orElse(null) }.map { use ->
            val json = runCatching { MAPPER.writeValueAsString(use._input()) }.getOrDefault("{}")
            ToolCall(id = use.id(), name = use.name(), inputJson = json)
        }
        val native = NativeContent(nativeKey(model), blocks.map { it.toParam() })
        // Token counts go to the private conversation log so cost per model can be worked out later.
        runCatching {
            val u = message.usage()
            lol.fucking.phone.core.ConvLog.event(
                "usage", "model", model,
                "in", u.inputTokens(), "out", u.outputTokens(),
                "cache_read", u.cacheReadInputTokens().orElse(0L), "cache_write", u.cacheCreationInputTokens().orElse(0L),
                "web_searches", u.serverToolUse().orElse(null)?.webSearchRequests() ?: 0L,
            )
        }
        if (BuildConfig.DEBUG) {
            val usage = message.usage()
            Log.d(TAG, "$model stop=${message.stopReason().orElse(null)?.asString()} " +
                "in=${usage.inputTokens()} out=${usage.outputTokens()} " +
                "cacheRead=${usage.cacheReadInputTokens().orElse(0L)} " +
                "cacheWrite=${usage.cacheCreationInputTokens().orElse(0L)}")
            message.stopDetails().orElse(null)?.let { Log.d(TAG, "stop details: $it") }
        }
        return ChatMessage.Assistant(text = text, toolCalls = calls, native = native)
    }

    private fun stopKind(message: Message): StopKind = when (message.stopReason().orElse(null)) {
        StopReason.END_TURN, StopReason.STOP_SEQUENCE -> StopKind.EndTurn
        StopReason.TOOL_USE -> StopKind.ToolUse
        StopReason.MAX_TOKENS, StopReason.MODEL_CONTEXT_WINDOW_EXCEEDED -> StopKind.MaxTokens
        StopReason.REFUSAL -> StopKind.Refusal
        StopReason.PAUSE_TURN -> StopKind.PauseTurn
        else -> StopKind.Other
    }

    // ---------------------------------------------------------------- request building

    private fun buildParams(request: TurnRequest, automaticCache: Boolean = true): MessageCreateParams {
        val caps = capsFor(request.model)
        val target = ReplayTarget(
            thinking = caps.adaptiveThinking,
            serverTools = request.webSearch && caps.webSearch,
        )
        val builder = MessageCreateParams.builder()
            .model(request.model)
            .maxTokens(request.maxTokens.toLong())
            .systemOfTextBlockParams(
                listOf(TextBlockParam.builder().text(request.system).cacheControl(HOUR).build())
            )
            .messages(request.messages.map { toParam(it, target) })
        // Automatic caching: the breakpoint follows the end of the conversation as it grows.
        if (automaticCache) builder.cacheControl(EPHEMERAL)

        if (caps.adaptiveThinking) {
            val thinking = ThinkingConfigAdaptive.builder()
            if (request.progressUpdates && caps.progressUpdates) {
                // Opus 5.5 writes its between-tool notes as progress-update thinking blocks, empty
                // unless display is "updates" (beta). Reasoning stays hidden either way.
                thinking.display(ThinkingConfigAdaptive.Display.of(DISPLAY_UPDATES))
                builder.putAdditionalHeader("anthropic-beta", BETA_THINKING_UPDATES)
            }
            builder.thinking(thinking.build())
            builder.outputConfig(OutputConfig.builder().effort(effortOf(request.effort)).build())
        }
        request.tools.forEach { builder.addTool(toolFor(it)) }
        if (target.serverTools) {
            // Haiku 5.5 isn't on the web_search_20260209 list; the older web_search_20250305
            // (no dynamic filtering) is the one documented as still available.
            if (SEARCH_TOOL == "basic" || (SEARCH_TOOL == "auto" && request.model.contains("haiku"))) {
                builder.addTool(com.anthropic.models.messages.WebSearchTool20250305.builder().maxUses(3L).build())
            } else {
                builder.addTool(webSearchTool())
            }
        }
        return builder.build()
    }

    /** What the request being built can carry in replayed assistant content. */
    private data class ReplayTarget(val thinking: Boolean, val serverTools: Boolean)

    private fun toParam(message: ChatMessage, target: ReplayTarget): MessageParam = when (message) {
        is ChatMessage.User -> MessageParam.ofUserOfContentBlockParams(message.parts.map(::userPart))
        is ChatMessage.Assistant -> {
            val native = message.native?.takeIf { it.key.startsWith(NATIVE_PREFIX) }
            val raw = native?.blocks.orEmpty()
            val nativeBlocks = raw.filterIsInstance<ContentBlockParam>()
            if (nativeBlocks.isNotEmpty() && nativeBlocks.size == raw.size && replayable(nativeBlocks, target)) {
                MessageParam.ofAssistantOfContentBlockParams(nativeBlocks)
            } else {
                MessageParam.ofAssistantOfContentBlockParams(portableAssistant(message, searchNote(nativeBlocks)))
            }
        }
    }

    /**
     * Native blocks go back unchanged unless the target can't legally carry them: server-tool
     * blocks (and the citations that point into them) need the server tool in the request, and
     * thinking blocks need a model with thinking on.
     */
    private fun replayable(blocks: List<ContentBlockParam>, target: ReplayTarget): Boolean = blocks.all { b ->
        when {
            b.isText() || b.isToolUse() -> true
            b.isThinking() || b.isRedactedThinking() -> target.thinking
            else -> target.serverTools
        }
    }

    private fun userPart(part: UserPart): ContentBlockParam = when (part) {
        is UserPart.Text -> ContentBlockParam.ofText(
            TextBlockParam.builder().text(part.text.ifBlank { "(silence)" }).build()
        )
        is UserPart.ToolResultPart -> ContentBlockParam.ofToolResult(
            ToolResultBlockParam.builder()
                .toolUseId(part.callId)
                .apply {
                    val image = part.imageJpeg
                    if (image == null) {
                        content(part.content.ifBlank { "(no output)" })
                    } else {
                        contentOfBlocks(
                            listOf(
                                ToolResultBlockParam.Content.Block.ofText(part.content.ifBlank { "Screenshot attached." }),
                                ToolResultBlockParam.Content.Block.ofImage(
                                    com.anthropic.models.messages.Base64ImageSource.builder()
                                        .mediaType(com.anthropic.models.messages.Base64ImageSource.MediaType.IMAGE_JPEG)
                                        .data(android.util.Base64.encodeToString(image, android.util.Base64.NO_WRAP))
                                        .build()
                                ),
                            )
                        )
                    }
                }
                .apply { if (part.isError) isError(true) }
                .build()
        )
    }

    /**
     * When a reply that used web search is replayed to a model without the search tool (the smart
     * model answered, the fast one continues), the search blocks are dropped. Say it searched, or the
     * next model takes the answer for a guess and retracts it.
     */
    private fun searchNote(blocks: List<ContentBlockParam>): String? {
        val queries = blocks.filter { it.isServerToolUse() }.mapNotNull { b ->
            runCatching {
                val input = b.serverToolUse().get()._input()
                Regex(""""query"\s*[:=]\s*"?([^",}]+)""").find(input.toString())?.groupValues?.get(1)
                    ?: input.toString().take(80)
            }.getOrNull()
        }
        if (blocks.none { it.isServerToolUse() || it.isWebSearchToolResult() }) return null
        val what = queries.distinct().take(3).joinToString("; ") { "\"$it\"" }
        // Say who searched: in the fast model's own voice, "answered from a web search" reads as a claim
        // it knows it can't have made (it has no search tool), and it "corrects" the answer.
        return "(The smarter model searched the web${if (what.isNotEmpty()) " for $what" else ""} and wrote this answer from the results.)"
    }

    private fun portableAssistant(message: ChatMessage.Assistant, note: String? = null): List<ContentBlockParam> {
        val blocks = ArrayList<ContentBlockParam>()
        if (note != null) blocks += ContentBlockParam.ofText(TextBlockParam.builder().text(note).build())
        if (message.text.isNotBlank()) {
            blocks += ContentBlockParam.ofText(TextBlockParam.builder().text(message.text).build())
        }
        for (call in message.toolCalls) {
            val input = ToolUseBlockParam.Input.builder()
            val obj = runCatching { JSONObject(call.inputJson) }.getOrDefault(JSONObject())
            for (name in obj.keys()) input.putAdditionalProperty(name, jsonValue(obj.opt(name)))
            blocks += ContentBlockParam.ofToolUse(
                ToolUseBlockParam.builder().id(call.id).name(call.name).input(input.build()).build()
            )
        }
        if (blocks.isEmpty()) {
            blocks += ContentBlockParam.ofText(TextBlockParam.builder().text("(no reply)").build())
        }
        return blocks
    }

    private fun toolFor(spec: ToolSpec): Tool = toolCache.getOrPut(spec) {
        val schema = runCatching { JSONObject(spec.inputSchema) }.getOrDefault(JSONObject())
        val properties = Tool.InputSchema.Properties.builder()
        schema.optJSONObject("properties")?.let { props ->
            for (name in props.keys()) properties.putAdditionalProperty(name, jsonValue(props.opt(name)))
        }
        val inputSchema = Tool.InputSchema.builder().properties(properties.build())
        schema.optJSONArray("required")?.let { req ->
            inputSchema.required((0 until req.length()).map { req.getString(it) })
        }
        for (name in schema.keys()) {
            if (name == "type" || name == "properties" || name == "required") continue
            inputSchema.putAdditionalProperty(name, jsonValue(schema.opt(name)))
        }
        Tool.builder()
            .name(spec.name)
            .description(spec.description)
            .inputSchema(inputSchema.build())
            .build()
    }

    private fun webSearchTool(): WebSearchTool20260209 {
        val location = UserLocation.builder()
            .type(JsonValue.from("approximate"))
            .timezone(ZoneId.systemDefault().id)
        Locale.getDefault().country.takeIf { it.length == 2 }?.let { location.country(it) }
        return WebSearchTool20260209.builder()
            .maxUses(3L)
            .userLocation(location.build())
            .build()
    }

    // ---------------------------------------------------------------- helpers

    private data class Caps(val adaptiveThinking: Boolean, val webSearch: Boolean, val progressUpdates: Boolean)

    /** What the SDK docs say each model family accepts. Unknown ids get the plainest request. */
    private fun capsFor(model: String): Caps {
        val id = model.lowercase(Locale.US)
        val gen5 = GEN5.containsMatchIn(id)
        val late4 = LATE4.any { id.startsWith(it) }
        val adaptive = gen5 || late4
        // web_search_20260209 model list: Fable/Mythos 5.x, Opus 5.5/5/4.8/4.7/4.6, Sonnet 5.5/5/4.6.
        // Claude Haiku 5.5 isn't on it and gets web_search_20250305 instead (see buildParams).
        val webSearch = adaptive
        // thinking.display "updates" (beta thinking-display-updates-2026-08-18): documented for
        // Opus 5.5, Sonnet 5.5, Fable 5 / 5.1 and Mythos 5 / 5.1.
        val updates = UPDATES_MODELS.containsMatchIn(id)
        return Caps(adaptiveThinking = adaptive, webSearch = webSearch, progressUpdates = updates)
    }

    private fun effortOf(effort: Effort): OutputConfig.Effort = when (effort) {
        Effort.LOW -> OutputConfig.Effort.LOW
        Effort.MEDIUM -> OutputConfig.Effort.MEDIUM
        Effort.HIGH -> OutputConfig.Effort.HIGH
    }

    private fun serverToolChip(name: String): String = when (name) {
        "web_search" -> "Searching the web"
        "web_fetch" -> "Reading a page"
        else -> name.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    private fun mapError(t: Throwable): ProviderException {
        if (t is ProviderException) return t
        if (BuildConfig.DEBUG) Log.d(TAG, "request failed", t)
        return when (t) {
            is UnauthorizedException, is PermissionDeniedException ->
                ProviderException(ProviderErrorKind.Auth, "Your Anthropic API key didn't work. Check it in Claude Phone settings.", t)
            is PaymentRequiredException ->
                ProviderException(ProviderErrorKind.Billing, "Your Anthropic account is out of credits.", t)
            is RateLimitException ->
                ProviderException(ProviderErrorKind.RateLimit, "I'm being rate limited. Try again in a moment.", t)
            is InternalServerException, is ServiceUnavailableException, is GatewayTimeoutException ->
                ProviderException(ProviderErrorKind.Overloaded, "Claude is overloaded right now. Try again in a moment.", t)
            is NotFoundException ->
                ProviderException(ProviderErrorKind.ModelNotFound, "That model isn't available. Check the model names in Claude Phone settings.", t)
            is AnthropicServiceException -> when (t.type().orElse(null)) {
                ErrorType.AUTHENTICATION_ERROR, ErrorType.PERMISSION_ERROR ->
                    ProviderException(ProviderErrorKind.Auth, "Your Anthropic API key didn't work. Check it in Claude Phone settings.", t)
                ErrorType.BILLING_ERROR ->
                    ProviderException(ProviderErrorKind.Billing, "Your Anthropic account is out of credits.", t)
                ErrorType.RATE_LIMIT_ERROR ->
                    ProviderException(ProviderErrorKind.RateLimit, "I'm being rate limited. Try again in a moment.", t)
                ErrorType.OVERLOADED_ERROR, ErrorType.API_ERROR, ErrorType.TIMEOUT_ERROR ->
                    ProviderException(ProviderErrorKind.Overloaded, "Claude is overloaded right now. Try again in a moment.", t)
                ErrorType.NOT_FOUND_ERROR ->
                    ProviderException(ProviderErrorKind.ModelNotFound, "That model isn't available. Check the model names in Claude Phone settings.", t)
                else ->
                    ProviderException(ProviderErrorKind.BadRequest, "Something went wrong talking to Claude.", t)
            }
            is AnthropicIoException, is IOException ->
                ProviderException(ProviderErrorKind.Network, "I can't reach Claude right now. Check your connection.", t)
            else -> {
                if (t.cause is IOException) {
                    ProviderException(ProviderErrorKind.Network, "I can't reach Claude right now. Check your connection.", t)
                } else {
                    ProviderException(ProviderErrorKind.Other, "Something went wrong talking to Claude.", t)
                }
            }
        }
    }

    private fun nativeKey(model: String) = NATIVE_PREFIX + model

    companion object {
        private const val TAG = "AnthropicProvider"
        const val NO_KEY_SPOKEN = "Add your Anthropic API key in Claude Phone settings"
        /** [NativeContent.key] prefix for every Anthropic model; any of them can replay it. */
        private const val NATIVE_PREFIX = "anthropic:"
        /** Which web search tool: "basic" (web_search_20250305) for every model, "filtered" (20260209) for every model, or "auto". */
        private const val SEARCH_TOOL = "basic"

        private val EPHEMERAL: CacheControlEphemeral = CacheControlEphemeral.builder().build()
        /**
         * Tools and system prompt (~40-50k tokens with MCP servers) don't change between sessions, and
         * real use is sporadic: an hour-long cache makes most "Hey Google"s warm, which saves most of
         * a second on the first round. Writes cost 2x instead of 1.25x; reads are 0.1x either way.
         */
        private val HOUR: CacheControlEphemeral = CacheControlEphemeral.builder().ttl(CacheControlEphemeral.Ttl.TTL_1H).build()
        private val MAPPER = jsonMapper()
        private val GEN5 = Regex("^claude-(opus|sonnet|haiku|fable|mythos)-5($|-)")
        private val UPDATES_MODELS = Regex("^claude-(opus-5-5|sonnet-5-5|fable-5|fable-5-1|mythos-5|mythos-5-1)($|-\\d{8})")
        private const val DISPLAY_UPDATES = "updates"
        private const val BETA_THINKING_UPDATES = "thinking-display-updates-2026-08-18"
        /** Text of a progress block standing in for work cut off by max_tokens; never spoken. */
        private const val INTERRUPTED_SENTINEL = "This part of the response was interrupted before it finished."
        private val LATE4 = listOf("claude-opus-4-6", "claude-opus-4-7", "claude-opus-4-8", "claude-sonnet-4-6")

        /** Tool specs are immutable data, so their SDK form is built once per process. */
        private val toolCache = ConcurrentHashMap<ToolSpec, Tool>()

        /** Detached so a cancelled turn never waits for a blocked socket read. */
        private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private var cachedKey: String? = null
        private var cachedClient: AnthropicClient? = null

        /** Watchdog limits for [streamTurn]. message_start normally lands in well under 2 s. */
        private const val FIRST_EVENT_MS = 8_000L
        private const val STREAM_GAP_MS = 20_000L
        private const val WATCH_TICK_MS = 250L
        private const val MAX_ATTEMPTS = 2
        private const val STALL_SPOKEN = "Claude isn't answering right now. Try again."

        /**
         * Forgets the cached client so the next request opens fresh connections. Not closed: another
         * stream (a speculation) may still be reading on it; its threads idle out on their own.
         */
        @Synchronized
        private fun dropClient() {
            cachedClient = null
            cachedKey = null
        }

        @Synchronized
        private fun clientFor(apiKey: String): AnthropicClient {
            val existing = cachedClient
            if (existing != null && cachedKey == apiKey) return existing
            existing?.let { runCatching { it.close() } }
            val client = AnthropicOkHttpClient.builder()
                .apiKey(apiKey)
                .maxRetries(2)
                .timeout(
                    Timeout.builder()
                        .connect(Duration.ofSeconds(10))
                        .read(Duration.ofSeconds(60))
                        .write(Duration.ofSeconds(20))
                        .request(Duration.ofMinutes(3))
                        .build()
                )
                .build()
            cachedKey = apiKey
            cachedClient = client
            return client
        }

        /** org.json value -> SDK JsonValue, preserving key order (Android's JSONObject is insertion-ordered). */
        private fun jsonValue(value: Any?): JsonValue {
            val plain = plain(value) ?: return JsonNull.of()
            return JsonValue.from(plain)
        }

        private fun plain(value: Any?): Any? = when (value) {
            null, JSONObject.NULL -> null
            is JSONObject -> LinkedHashMap<String, Any?>().also { map ->
                for (k in value.keys()) map[k] = plain(value.opt(k))
            }
            is JSONArray -> (0 until value.length()).map { plain(value.opt(it)) }
            else -> value
        }
    }
}
