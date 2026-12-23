package lol.fucking.phone.brain

import android.content.Context
import android.os.BatteryManager
import android.util.Log
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import lol.fucking.phone.BuildConfig
import lol.fucking.phone.core.Approvals
import lol.fucking.phone.core.ConvLog
import lol.fucking.phone.core.BrainEvent
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.settings.Prefs
import lol.fucking.phone.tools.ToolRegistry
import org.json.JSONException
import org.json.JSONObject

/**
 * One spoken conversation (one takeover session). Keeps message history across turns.
 *
 * Each [send] runs one agentic turn: stream a reply (text deltas and clean sentences go out as they
 * arrive), run any tool calls, feed all results back in one user message, and repeat until the model
 * ends its turn (at most [MAX_ITERATIONS] model calls). The fast model can hand the turn to the smart
 * model with the internal `ask_smarter_model` tool, and either model ends a turn that needs an answer
 * with `listen_for_reply`. Model access goes through [ModelProvider]; no SDK types live here.
 */
class ClaudeConversation(
    context: Context,
    private val tools: ToolRegistry,
    private val toolContext: ToolContext,
) {
    private val appContext: Context = context.applicationContext
    private val prefs = Prefs(appContext)
    private val provider: ModelProvider = ModelProviders.create(prefs)

    /** Committed history. Only touched while holding [historyLock]. */
    private val history = ArrayList<ChatMessage>(RecentConversation.resume(prefs.followUpMinutes))
    private val historyLock = Mutex()
    private val activeTurn = AtomicReference<Job?>(null)

    // Computed once per session so the cached prefix (tools + system) stays byte-identical.
    private val phoneTools: List<ToolSpec> by lazy {
        RecentConversation.mcpToolNames = tools.all.filterIsInstance<lol.fucking.phone.tools.McpPhoneTool>().map { it.spec.name }.toSet()
        tools.all.map { it.spec }
    }
    /**
     * The main model searches the web itself (basic web search: one quick search beat handing off to
     * Sonnet, ~5 s vs ~9 s on Haiku). Only Haiku keeps a hand-off, for hard reasoning or long writing;
     * a main model like Opus answers everything, since handing it off to Sonnet would be a downgrade.
     */
    private val fastSearches: Boolean = true
    private val fastHandsOff: Boolean by lazy { prefs.fastModel.contains("haiku") }
    private val fastTools: List<ToolSpec> by lazy {
        if (fastHandsOff) phoneTools + InternalTools.listenForReply + InternalTools.askSmarterModel
        else phoneTools + InternalTools.listenForReply
    }
    private val smartTools: List<ToolSpec> by lazy { phoneTools + InternalTools.listenForReply }
    // Read once per session, like the tools, so the cached prefix stays byte-identical.
    private val ownNumbers: List<String> by lazy {
        lol.fucking.phone.tools.Lines.list(appContext).mapNotNull { l -> l.number?.let { "${l.name} $it" } }
    }
    private val sentTexts: List<String> by lazy { lol.fucking.phone.tools.SentTexts.promptLines(appContext) }
    private val fastSystem: String by lazy {
        SystemPrompt.build(ModelTier.Fast, phoneTools, handsOff = fastHandsOff, ownNumbers = ownNumbers, sentTexts = sentTexts)
    }
    private val smartSystem: String by lazy {
        SystemPrompt.build(ModelTier.Smart, phoneTools, ownNumbers = ownNumbers, sentTexts = sentTexts)
    }

    /** Sends one user utterance and streams the turn's events. Cold flow: collecting runs the turn. */
    fun send(userText: String): Flow<BrainEvent> = channelFlow {
        val out = this
        val turn = launch(start = CoroutineStart.LAZY) {
            historyLock.withLock { runTurn(userText.trim(), out) }
        }
        // A new utterance supersedes whatever was still running.
        activeTurn.getAndSet(turn)?.cancel()
        turn.start()
        turn.join()
        activeTurn.compareAndSet(turn, null)
    }

    /**
     * Warms the prompt cache for the first turn (the fast model's tools + system prompt), so it is
     * hot by the time the user's first utterance is transcribed. Must mirror runTurn's fast request
     * exactly (model, tools, system, effort, no web search, no progress updates). Best effort.
     */
    suspend fun prewarm() {
        provider.prewarm(
            TurnRequest(
                model = prefs.fastModel,
                system = fastSystem,
                messages = emptyList(),
                tools = fastTools,
                maxTokens = FAST_MAX_TOKENS,
                effort = Effort.LOW,
                webSearch = fastSearches,
                progressUpdates = fastSearches,
            )
        )
    }

    /** A first model round started early on a settled partial transcript ([speculate]). */
    private class Speculation(
        val text: String,
        val working: List<ChatMessage>,
        val events: Channel<ProviderEvent>,
        val job: Job,
        val startedAt: Long,
    )

    @Volatile private var speculation: Speculation? = null
    private val speculationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Starts the first (fast-model) round for [userText] while the recognizer is still deciding the
     * user is done. Only the model's response is buffered: no tool runs and nothing is committed or
     * spoken until [send] arrives with matching text. A mismatch or [dropSpeculation] cancels it.
     */
    fun speculate(userText: String) {
        val text = userText.trim()
        if (text.isEmpty() || START_OVER.matches(text.lowercase().trim(' ', '.', '!', ','))) return
        val current = speculation
        if (current != null && sameWords(current.text, text)) return
        current?.job?.cancel()
        if (historyLock.isLocked) return
        val working = ArrayList(history)
        append(working, ChatMessage.User(listOf(UserPart.Text(contextLine()), UserPart.Text(text))))
        val request = requestFor(ModelTier.Fast, working)
        val events = Channel<ProviderEvent>(Channel.UNLIMITED)
        val job = speculationScope.launch {
            try {
                provider.streamTurn(request).collect { events.send(it) }
                events.close()
            } catch (e: CancellationException) {
                events.close(e)
            } catch (e: Throwable) {
                events.close(e)
            }
        }
        speculation = Speculation(text, working, events, job, android.os.SystemClock.elapsedRealtime())
        ConvLog.event("speculate", "text", text)
    }

    fun dropSpeculation() {
        speculation?.job?.cancel()
        speculation = null
    }

    /** Takes the speculation if it was for these words (ignoring case and punctuation). */
    private fun claimSpeculation(userText: String): Speculation? {
        val s = speculation ?: return null
        speculation = null
        if (sameWords(s.text, userText) && !s.job.isCancelled) return s
        s.job.cancel()
        ConvLog.event("speculation_discarded", "guessed", s.text)
        return null
    }

    private fun sameWords(a: String, b: String): Boolean {
        fun norm(x: String) = x.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
        return norm(a) == norm(b)
    }

    private fun requestFor(tier: ModelTier, working: List<ChatMessage>): TurnRequest {
        val smart = tier == ModelTier.Smart
        return TurnRequest(
            model = if (smart) prefs.smartModel else prefs.fastModel,
            system = if (smart) smartSystem else fastSystem,
            messages = working.toList(),
            tools = if (smart) smartTools else fastTools,
            maxTokens = if (smart) SMART_MAX_TOKENS else FAST_MAX_TOKENS,
            effort = if (smart) Effort.MEDIUM else Effort.LOW,
            webSearch = smart || fastSearches,
            progressUpdates = smart || fastSearches,
        )
    }

    /** Cancels any in-flight request (the user interrupted or dismissed). */
    fun cancel() {
        dropSpeculation()
        activeTurn.get()?.cancel()
    }

    // ------------------------------------------------------------------ the turn

    /** Mutable bookkeeping for one turn, used to leave history valid if the turn is cut short. */
    private class TurnState {
        /** Text streamed for the model call in progress (not yet part of a completed message). */
        val partial = StringBuilder()
        /** Tool calls of the last appended assistant message whose results are not yet appended. */
        var pendingCalls: List<ToolCall>? = null
        val results = LinkedHashMap<String, UserPart.ToolResultPart>()
        /** True once this turn produced anything worth keeping in history. */
        var progressed = false
    }

    private suspend fun runTurn(userText: String, out: SendChannel<BrainEvent>) {
        if (userText.isEmpty()) {
            out.send(BrainEvent.TurnDone(expectsReply = false))
            return
        }
        // The only place a spoken yes counts: a plain yes approves what's waiting (a draft, a call, a link,
        // a deletion), and anything else drops it, so no later turn can run it.
        val asked = Approvals.current() != null
        Approvals.heard(userText)
        ConvLog.event("turn_start", "user", userText, "history_messages", history.size)
        if (START_OVER.matches(userText.lowercase().trim(' ', '.', '!', ','))) {
            ConvLog.event("start_over")
            history.clear()
            RecentConversation.clear()
            out.send(BrainEvent.Sentence("Okay, starting fresh."))
            out.send(BrainEvent.TurnDone(expectsReply = true))
            return
        }
        // A plain "no" to what was waiting ends it right here: no model round, and the card shows it.
        // "No, make it say..." still goes to the model.
        if (asked && lol.fucking.phone.core.DraftReplies.isPlainNo(userText)) {
            lol.fucking.phone.core.DraftEvents.cancelledByVoice()
            dropSpeculation()
            ConvLog.event("draft_cancelled", "by", "voice")
            append(history, ChatMessage.User(listOf(UserPart.Text(contextLine()), UserPart.Text(userText))))
            append(history, ChatMessage.Assistant(text = "Cancelled. (What was waiting for a yes was dropped: nothing was sent or done.)"))
            RecentConversation.save(history)
            out.send(BrainEvent.TextDelta("Cancelled."))
            out.send(BrainEvent.Sentence("Cancelled."))
            out.send(BrainEvent.TurnDone(expectsReply = false))
            return
        }
        val early = claimSpeculation(userText)
        val working = if (early != null) ArrayList(early.working) else ArrayList(history).also {
            append(it, ChatMessage.User(listOf(UserPart.Text(contextLine()), UserPart.Text(userText))))
        }
        if (early != null) {
            ConvLog.event("speculation_used", "head_start_ms", android.os.SystemClock.elapsedRealtime() - early.startedAt)
        }
        val state = TurnState()
        try {
            loop(working, state, out, early?.events)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProviderException) {
            ConvLog.event("turn_failed", "kind", e.javaClass.simpleName, "spoken", e.spoken, "detail", e.message)
            out.send(BrainEvent.Failed(e.spoken))
        } catch (e: Throwable) {
            if (BuildConfig.DEBUG) Log.d(TAG, "turn failed", e)
            ConvLog.event("turn_failed", "kind", e.javaClass.name, "detail", e.message, "stack", e.stackTraceToString().take(3000))
            out.send(BrainEvent.Failed("Sorry, something went wrong."))
        } finally {
            // Commit only coherent history. A turn that produced nothing (failed or interrupted before
            // any reply) is dropped, so a stale request can never be acted on later.
            if (state.progressed || state.partial.isNotBlank()) {
                salvage(working, state)
                history.clear()
                history.addAll(working)
                RecentConversation.save(history)
            }
        }
    }

    private suspend fun loop(
        working: MutableList<ChatMessage>,
        state: TurnState,
        out: SendChannel<BrainEvent>,
        firstRound: Channel<ProviderEvent>? = null,
    ) {
        var prefetched = firstRound
        var tier = ModelTier.Fast
        val splitter = SentenceSplitter()
        var spokeAny = false
        var actedAny = false
        var needsSpace = false
        var leadInSpoken = false

        suspend fun say(sentence: String) {
            out.send(BrainEvent.Sentence(sentence))
            spokeAny = true
        }

        suspend fun speakLine(line: String) {
            out.send(BrainEvent.TextDelta(if (needsSpace) " $line" else line))
            needsSpace = true
            say(line)
        }

        var iteration = 0
        while (true) {
            if (iteration++ >= MAX_ITERATIONS) {
                out.send(BrainEvent.Failed("Sorry, that took too many steps. Try asking a simpler way."))
                return
            }
            val request = requestFor(tier, working)
            // The first fast round may already be streaming from a speculation on the same words.
            val stream = prefetched?.takeIf { tier == ModelTier.Fast }?.receiveAsFlow() ?: provider.streamTurn(request)
            prefetched = null

            state.partial.setLength(0)
            splitter.reset()
            var completed: ProviderEvent.Completed? = null
            val roundStart = android.os.SystemClock.elapsedRealtime()
            var firstTextMs = -1L
            stream.collect { event ->
                when (event) {
                    is ProviderEvent.TextDelta -> {
                        if (firstTextMs < 0) firstTextMs = android.os.SystemClock.elapsedRealtime() - roundStart
                        state.partial.append(event.text)
                        val shown = SpeechText.cleanDelta(event.text)
                        if (shown.isNotEmpty()) {
                            val gap = needsSpace && !shown.first().isWhitespace()
                            out.send(BrainEvent.TextDelta(if (gap) " $shown" else shown))
                            needsSpace = false
                        }
                        for (s in splitter.push(event.text)) say(s)
                    }
                    ProviderEvent.TextEnd -> {
                        for (s in splitter.flush()) say(s)
                        if (state.partial.isNotBlank()) needsSpace = true
                    }
                    is ProviderEvent.ProgressUpdate -> {
                        // Text already streamed is a different passage: speak it first.
                        for (s in splitter.flush()) say(s)
                        if (state.partial.isNotBlank()) needsSpace = true
                        for (line in progressLines(event.text)) speakLine(line)
                    }
                    is ProviderEvent.ServerToolStarted -> {
                        // Server-side tools (web search) run on Anthropic's side: log them so the
                        // conversation log shows whether an answer actually searched.
                        ConvLog.event("server_tool", "name", event.name, "round_ms", android.os.SystemClock.elapsedRealtime() - roundStart)
                        out.send(BrainEvent.ToolStarted(event.name, event.chip))
                    }
                    is ProviderEvent.ServerToolFinished -> {
                        ConvLog.event("server_tool_done", "name", event.name, "is_error", event.isError, "round_ms", android.os.SystemClock.elapsedRealtime() - roundStart)
                        out.send(BrainEvent.ToolFinished(event.name, event.chip, event.isError))
                    }
                    is ProviderEvent.Completed -> completed = event
                }
            }

            val done = completed
                ?: throw ProviderException(ProviderErrorKind.Other, "Sorry, I lost the connection to Claude.")
            val reply = done.message
            ConvLog.event(
                "model_round",
                "model", request.model,
                "stop", done.stop.toString(),
                "ms", android.os.SystemClock.elapsedRealtime() - roundStart,
                "first_text_ms", firstTextMs,
                "text", reply.text,
                "tool_calls", org.json.JSONArray(reply.toolCalls.map {
                    JSONObject().put("name", it.name).put("input", runCatching { JSONObject(it.inputJson) }.getOrDefault(it.inputJson))
                }),
            )

            val escalation = reply.toolCalls.firstOrNull { it.name == InternalTools.ESCALATE }
            if (escalation != null && tier == ModelTier.Fast && done.stop in ESCALATABLE) {
                // Drop the fast model's reply entirely (including its unspoken tail) and redo the turn
                // on the smart model with the same history (including any tool rounds already done
                // this turn). The smart model's answer starts with a clean slate.
                splitter.reset()
                state.partial.setLength(0)
                spokeAny = false
                needsSpace = false
                tier = ModelTier.Smart
                ConvLog.event("escalated", "reason", reasonOf(escalation))
                out.send(BrainEvent.Escalated(reasonOf(escalation)))
                continue
            }
            for (s in splitter.flush()) say(s)

            when (done.stop) {
                StopKind.Refusal -> {
                    // Never run tools from a refused response; keep only what was said.
                    val spoken = reply.text
                    state.partial.setLength(0)
                    speakLine(REFUSAL_LINE)
                    append(working, ChatMessage.Assistant(text = "$spoken $REFUSAL_LINE".trim()))
                    state.progressed = true
                    out.send(BrainEvent.TurnDone(expectsReply = false))
                    return
                }

                StopKind.MaxTokens -> {
                    // A truncated tool call may parse as a valid partial object: don't run it.
                    val spoken = reply.text
                    state.partial.setLength(0)
                    if (spoken.isBlank()) speakLine(TOO_LONG_LINE)
                    append(working, ChatMessage.Assistant(text = spoken.ifBlank { TOO_LONG_LINE }))
                    state.progressed = true
                    out.send(BrainEvent.TurnDone(expectsReply = false))
                    return
                }

                StopKind.PauseTurn -> {
                    // Server tool loop paused; resend as-is and the server resumes.
                    state.partial.setLength(0)
                    append(working, reply)
                    state.progressed = true
                    continue
                }

                StopKind.EndTurn, StopKind.ToolUse, StopKind.Other -> Unit
            }

            state.partial.setLength(0)
            append(working, reply)
            state.progressed = true

            val calls = reply.toolCalls
            if (calls.isEmpty()) {
                // An empty reply with nothing done means "that wasn't for me" (overheard talk, a TV):
                // end silently instead of answering a conversation the user is having with someone else.
                if (!spokeAny && actedAny) speakLine("Done.")
                if (!spokeAny && !actedAny) ConvLog.event("silent_reply")
                // listen_for_reply is the real signal, but the model sometimes asks a genuine question
                // ("Text Jamie: running late?") and forgets the tool. Listen then too, unless the
                // question is a reflexive offer of more help, which would loop the conversation.
                out.send(BrainEvent.TurnDone(expectsReply = isRealQuestion(reply.text)))
                return
            }

            state.pendingCalls = calls
            state.results.clear()
            // listen_for_reply next to real tools would end the turn before their results are ever
            // spoken: run the tools, defer the listen, and let the model report first.
            val realTools = calls.any { it.name != InternalTools.LISTEN && it.name != InternalTools.ESCALATE }
            var listen = false
            val spokenById = HashMap<String, String?>()
            for (call in calls) {
                state.results[call.id] = when (call.name) {
                    InternalTools.LISTEN -> if (realTools) {
                        UserPart.ToolResultPart(call.id, LISTEN_DEFERRED)
                    } else {
                        listen = true
                        UserPart.ToolResultPart(call.id, "Listening for the user's spoken reply.")
                    }
                    InternalTools.ESCALATE ->
                        UserPart.ToolResultPart(call.id, "You are already the smarter model. Answer directly.", isError = true)
                    else -> {
                        actedAny = true
                        // A lookup still running after a moment gets a short spoken lead-in, unless the
                        // model already said something with the call or a lead-in was already spoken.
                        val leadIn = LeadIns.phraseFor(call.name, call.inputJson)?.takeIf { reply.text.isBlank() && !leadInSpoken }
                        val ran = if (leadIn == null) runTool(call, out) else coroutineScope {
                            val timer = launch {
                                delay(LeadIns.AFTER_MS)
                                leadInSpoken = true
                                ConvLog.event("lead_in", "tool", call.name, "text", leadIn)
                                withContext(NonCancellable) { speakLine(leadIn) }
                            }
                            try {
                                runTool(call, out)
                            } finally {
                                timer.cancel()
                            }
                        }
                        ran.also { (part, spoken) -> spokenById[call.id] = spoken.takeIf { !part.isError } }.first
                    }
                }
            }
            append(working, ChatMessage.User(calls.map { state.results.getValue(it.id) }))
            state.pendingCalls = null
            state.results.clear()

            // Simple commands answer themselves: when every tool gave its own spoken line, speak it
            // and end the turn without another model round.
            if (!listen && calls.all { spokenById[it.id] != null }) {
                val line = calls.joinToString(" ") { spokenById.getValue(it.id)!! }
                // If the model already said something with the call, don't repeat it.
                if (reply.text.isBlank()) {
                    ConvLog.event("tool_spoke", "text", line)
                    speakLine(line)
                    append(working, ChatMessage.Assistant(text = line))
                } else {
                    append(working, ChatMessage.Assistant(text = "(done)"))
                }
                out.send(BrainEvent.TurnDone(expectsReply = false))
                return
            }

            if (listen) {
                // No extra round trip: the tool_result above keeps history valid for the reply.
                out.send(BrainEvent.TurnDone(expectsReply = true))
                return
            }
        }
    }

    /** Runs one tool; also returns its own complete spoken reply, if it has one. */
    private suspend fun runTool(call: ToolCall, out: SendChannel<BrainEvent>): Pair<UserPart.ToolResultPart, String?> {
        val input = try {
            JSONObject(call.inputJson)
        } catch (e: JSONException) {
            val err = JSONObject().put("INVALID_JSON", call.inputJson).toString()
            return UserPart.ToolResultPart(call.id, err, isError = true) to null
        }
        val tool = tools.find(call.name)
        val chip = tool?.let { runCatching { it.chipFor(input) }.getOrNull() }
            ?: call.name.replace('_', ' ').replaceFirstChar { it.uppercase() }
        out.send(BrainEvent.ToolStarted(call.name, chip))
        val toolStart = android.os.SystemClock.elapsedRealtime()
        val result = try {
            withContext(Dispatchers.IO) { tools.execute(call.name, input, toolContext) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (BuildConfig.DEBUG) Log.d(TAG, "tool ${call.name} threw", e)
            ToolResult("The tool failed: ${e.message ?: e.javaClass.simpleName}", isError = true)
        }
        ConvLog.event(
            "tool_result",
            "name", call.name,
            "ms", android.os.SystemClock.elapsedRealtime() - toolStart,
            "is_error", result.isError,
            "chip", result.chip ?: chip,
            "text", result.text,
            "image_bytes", result.imageJpeg?.size,
        )
        out.send(BrainEvent.ToolFinished(call.name, result.chip ?: chip, result.isError, result.card.takeIf { !result.isError }))
        // A card already shows the details on screen: the spoken answer should sum up, not read them out.
        val content = if (result.card != null && !result.isError) {
            result.text + "\n(A card on screen shows these details. Reply with ONE short sentence: who or the " +
                "headline only. No count up front, no quotes, no list, no numbers the card shows.)"
        } else result.text
        return UserPart.ToolResultPart(call.id, content, result.isError, result.imageJpeg) to result.spoken
    }

    /** Makes an interrupted turn's tail valid: every tool call gets a result, partial speech is kept. */
    private fun salvage(working: MutableList<ChatMessage>, state: TurnState) {
        state.pendingCalls?.let { calls ->
            val parts = calls.map { call ->
                state.results[call.id]
                    ?: UserPart.ToolResultPart(
                        call.id,
                        "Interrupted by the user before a result came back; it may or may not have completed.",
                        isError = true,
                    )
            }
            append(working, ChatMessage.User(parts))
            state.pendingCalls = null
            return
        }
        val partial = state.partial.toString().trim()
        if (partial.isNotEmpty()) {
            append(working, ChatMessage.Assistant(text = "$partial (interrupted)"))
        }
        state.partial.setLength(0)
    }

    // ------------------------------------------------------------------ helpers

    /** Appends, merging same-role neighbours so roles always alternate. */
    private fun append(list: MutableList<ChatMessage>, message: ChatMessage) {
        val last = list.lastOrNull()
        when {
            last is ChatMessage.User && message is ChatMessage.User ->
                list[list.lastIndex] = ChatMessage.User(last.parts + message.parts)
            last is ChatMessage.Assistant && message is ChatMessage.Assistant ->
                list[list.lastIndex] = mergeAssistant(last, message)
            else -> list += message
        }
    }

    private fun mergeAssistant(a: ChatMessage.Assistant, b: ChatMessage.Assistant): ChatMessage.Assistant {
        val native = if (a.native != null && b.native != null && a.native.key == b.native.key) {
            NativeContent(a.native.key, a.native.blocks + b.native.blocks)
        } else {
            null
        }
        return ChatMessage.Assistant(
            text = listOf(a.text, b.text).filter { it.isNotBlank() }.joinToString(" "),
            toolCalls = a.toolCalls + b.toolCalls,
            native = native,
        )
    }

    /** A progress note as at most two short spoken sentences, clean for TTS. */
    private fun progressLines(note: String): List<String> {
        val splitter = SentenceSplitter()
        val sentences = splitter.push(note) + splitter.flush()
        val out = ArrayList<String>(2)
        var length = 0
        for (s in sentences) {
            if (out.size == MAX_PROGRESS_SENTENCES || length + s.length > MAX_PROGRESS_CHARS) break
            out += s
            length += s.length
        }
        if (out.isEmpty() && sentences.isNotEmpty()) {
            // One long sentence: cut it at a word boundary rather than read a paragraph.
            val first = sentences.first()
            val cut = first.lastIndexOf(' ', MAX_PROGRESS_CHARS).takeIf { it > 0 } ?: MAX_PROGRESS_CHARS
            out += first.take(cut).trimEnd(',', ';', ':', ' ') + "."
        }
        return out
    }

    private fun reasonOf(call: ToolCall): String =
        runCatching { JSONObject(call.inputJson).optString("reason") }.getOrNull()
            ?.trim()?.takeIf { it.isNotEmpty() } ?: "needs more thought"

    /** Volatile per-turn context. Lives in the user message so the cached prefix never changes. */
    private fun contextLine(): String {
        val now = ZonedDateTime.now()
        val date = now.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy 'at' h:mm a", Locale.US))
        val tz = TimeZone.getDefault()
        val tzShort = tz.getDisplayName(tz.inDaylightTime(Date()), TimeZone.SHORT, Locale.US)
        val locked = runCatching { toolContext.isLocked() }.getOrDefault(false)
        val sb = StringBuilder("[Phone context: ")
            .append(date).append(", time zone ").append(tz.id).append(" (").append(tzShort).append("). ")
            .append(if (locked) "Phone is locked." else "Phone is unlocked.")
        batteryLine()?.let { sb.append(' ').append(it) }
        return sb.append(']').toString()
    }

    private fun batteryLine(): String? = runCatching {
        val bm = appContext.getSystemService(BatteryManager::class.java) ?: return@runCatching null
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (pct !in 0..100) return@runCatching null
        "Battery $pct%" + if (bm.isCharging) ", charging." else "."
    }.getOrNull()

    /** A question that needs an answer, as opposed to a reflexive offer of more help. */
    private fun isRealQuestion(replyText: String): Boolean {
        val text = replyText.trim().lowercase()
        if (!text.endsWith("?")) return false
        // Only the final sentence counts: everything after the last sentence end before the "?".
        val body = text.dropLast(1)
        val last = body.substring(body.indexOfLast { it == '.' || it == '!' || it == '?' } + 1)
        return GENERIC_OFFERS.none { last.contains(it) }
    }

    private companion object {
        /** Offers that end a turn in a question without needing an answer; never reopen the mic for these. */
        val GENERIC_OFFERS = listOf(
            "anything else", "something else", "help with anything", "help you with", "can i help",
            "want me to do anything", "need anything", "is there anything", "what else",
        )
        const val TAG = "ClaudeConversation"
        const val MAX_ITERATIONS = 8
        const val FAST_MAX_TOKENS = 2048
        /** Opus thinks at medium effort and may search; thinking counts toward max_tokens. */
        const val SMART_MAX_TOKENS = 4096
        const val REFUSAL_LINE = "Sorry, I can't help with that one."
        const val MAX_PROGRESS_SENTENCES = 2
        const val MAX_PROGRESS_CHARS = 160
        const val TOO_LONG_LINE = "Sorry, that answer ran long. Try asking a narrower question."
        const val LISTEN_DEFERRED = "Not opened yet: first tell the user the results of the other tools " +
            "you just called, then call listen_for_reply again if you still need an answer."
        /** Stops after which an ask_smarter_model call is honoured (never from a refusal or truncation). */
        val ESCALATABLE = setOf(StopKind.EndTurn, StopKind.ToolUse, StopKind.Other)
    }
}

private val START_OVER = Regex("(let's |lets )?(start over|start fresh|new conversation|new chat|forget (all )?that|reset( the conversation)?)")

/**
 * The last conversation, kept in memory (never on disk) so a new "Hey Google" within a few minutes
 * picks up where it left off, like Gemini. Cleared when the window passes or the process dies.
 */
internal object RecentConversation {
    private const val MAX_MESSAGES = 40
    private val lock = Any()
    private var messages: List<ChatMessage> = emptyList()
    private var savedAt = 0L

    fun save(history: List<ChatMessage>) = synchronized(lock) {
        messages = trim(history)
        savedAt = android.os.SystemClock.elapsedRealtime()
    }

    fun clear() = synchronized(lock) { messages = emptyList() }

    /**
     * The carried history if the last turn ended within [minutes], else nothing. Phone readings and
     * drafts from those earlier sessions are marked stale (see [markStale]).
     */
    fun resume(minutes: Int): List<ChatMessage> = synchronized(lock) {
        val fresh = minutes > 0 && messages.isNotEmpty() &&
            android.os.SystemClock.elapsedRealtime() - savedAt < minutes * 60_000L
        if (!fresh) messages = emptyList()
        markStale(messages)
    }

    private const val STALE_PREFIX = "(Read in an earlier conversation,"

    /** Tools whose result is a reading of the phone that can change any moment. */
    private val LIVE_DATA_TOOLS = setOf(
        "read_texts", "list_texts", "read_notifications", "recent_calls", "get_events", "list_reminders", "list_notes",
        "search_notes", "find_photos", "timer_status", "now_playing", "battery", "get_next_alarm", "weather",
        "where_am_i",
    )

    /** Tools whose first call only drafts or holds something until the user says yes. */
    private val DRAFT_TOOLS = setOf("send_text", "send_photo", "reply_to_notification")
    private val HELD_TOOLS = setOf("call", "open_url")

    private val LIVE_PICTURE_TOOLS = setOf("look_through_camera", "look_at_screen")

    /**
     * A new session must re-read the phone, not answer from what an earlier session saw ("Nothing new
     * since your last check", "Still the same five"), and must not offer a draft that's long gone. So
     * earlier readings become a note to read again, and earlier drafts are marked gone. Pictures are
     * kept. Within one session nothing is touched, so follow-ups still see their results.
     */
    /** Remote MCP tools (Todoist and so on): their results are live data too ("Still nine tasks"). */
    @Volatile var mcpToolNames: Set<String> = emptySet()

    private fun isMcpTool(name: String?): Boolean = name != null && name in mcpToolNames

    private fun markStale(history: List<ChatMessage>): List<ChatMessage> {
        if (history.isEmpty()) return history
        val toolName = history.filterIsInstance<ChatMessage.Assistant>()
            .flatMap { it.toolCalls }.associate { it.id to it.name }
        return history.map { message ->
            if (message !is ChatMessage.User) return@map message
            ChatMessage.User(message.parts.map { part ->
                if (part !is UserPart.ToolResultPart || part.isError) return@map part
                val name = toolName[part.callId]
                when {
                    // Keep the reading and put the note in front: replacing it made Haiku think its earlier
                    // answers were invented ("the tool returned no real data, I made those up").
                    // Pictures of the moment (camera, screen): keep the picture, mark it as then, not now.
                    name in LIVE_PICTURE_TOOLS && !part.content.startsWith(STALE_PREFIX) -> part.copy(
                        content = "$STALE_PREFIX this picture shows that moment only. For anything about now, " +
                            "take a new one and don't compare with this.)\n${part.content}",
                    )
                    (name in LIVE_DATA_TOOLS || isMcpTool(name)) && !part.content.startsWith(STALE_PREFIX) -> part.copy(
                        content = "$STALE_PREFIX it may be out of date. Call $name again for anything current " +
                            "instead of comparing with this.)\n${part.content}",
                        imageJpeg = null,
                    )
                    (name in DRAFT_TOOLS && part.content.startsWith("Drafted")) ||
                        (name in HELD_TOOLS && part.content.startsWith("Held")) -> part.copy(
                        content = "(From an earlier conversation: this never went ahead and is no longer " +
                            "waiting; don't offer to finish it.)\n${part.content}",
                    )
                    // Pictures stay (a carried conversation is at most ~10 minutes, ~1.5k tokens each):
                    // dropping one, even with a note saying it was seen, made Haiku decide its earlier
                    // description was invented ("the photo tool didn't actually give me the image").
                    else -> part
                }
            })
        }
    }

    /** Keeps the last [MAX_MESSAGES], starting at a user message that isn't a tool result. */
    private fun trim(history: List<ChatMessage>): List<ChatMessage> {
        if (history.size <= MAX_MESSAGES) return history.toList()
        var start = history.size - MAX_MESSAGES
        while (start < history.size) {
            val m = history[start]
            if (m is ChatMessage.User && m.parts.none { it is UserPart.ToolResultPart }) break
            start++
        }
        return history.subList(start, history.size).toList()
    }
}
