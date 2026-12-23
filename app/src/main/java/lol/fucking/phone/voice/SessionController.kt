@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package lol.fucking.phone.voice

import lol.fucking.phone.core.ConvLog
import android.app.KeyguardManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.BuildConfig
import lol.fucking.phone.brain.ClaudeConversation
import lol.fucking.phone.core.Approvals
import lol.fucking.phone.core.BrainEvent
import lol.fucking.phone.core.Chip
import lol.fucking.phone.core.SessionPhase
import lol.fucking.phone.core.SessionState
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.settings.Prefs
import lol.fucking.phone.shell.ShellBridge
import lol.fucking.phone.tools.ToolRegistry
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** How the session was opened. */
enum class Entry { HOTWORD, SIDE_KEY, MANUAL }

/**
 * Runs one takeover session: listen -> Claude -> speak -> maybe follow up -> close.
 * The UI renders [state] and calls the methods below. Every public method is called on the main
 * thread; state lives on the main dispatcher.
 */
class SessionController(context: Context) {
    private val app = context.applicationContext
    private val prefs = Prefs(app)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)
    private val audio = app.getSystemService(AudioManager::class.java)

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> debug("uncaught ${e.javaClass.simpleName}") }
    )

    private val listener = Listener(app)
    private val speaker = Speaker(app)

    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _finished = MutableSharedFlow<Unit>(replay = 1)
    /** Emits once when the session is over and the screen should close. */
    val finished: Flow<Unit> = _finished.take(1)

    private val unlockChannel = Channel<Unit>(Channel.CONFLATED)
    /**
     * Emits when a tool needs the keyguard dismissed. The activity calls
     * KeyguardManager.requestDismissKeyguard and reports back with [onUnlockResult].
     */
    val unlockRequests: Flow<Unit> = unlockChannel.receiveAsFlow()

    private val toolContext = SessionToolContext()

    @Volatile private var conversationInstance: ClaudeConversation? = null
    // Built off the main thread while the user is still talking.
    private val conversation: Deferred<ClaudeConversation> =
        scope.async(Dispatchers.Default, start = CoroutineStart.LAZY) {
            ClaudeConversation(app, ToolRegistry(app), toolContext).also { conversationInstance = it }
        }

    // Main-thread session bookkeeping.
    private var entry = Entry.MANUAL
    /** A typed debug request waiting to be used as the next utterance. */
    private var typedText: String? = null
    private val typedSession: Boolean get() = typedText != null || startedTyped
    private var startedTyped = false
    private var started = false
    private var closed = false
    private var sessionJob: Job? = null
    private var listening = false
    private var turnActive = false
    private var turns = 0
    /** Automatic re-listens in a row (follow-up questions, continued conversation); capped. */
    private var followUps = 0
    /** The user produced recognizable words at some point in this session. */
    private var userSpoke = false
    /**
     * Done once this session may act: at once for the side key or a typed test, and for a card opened by a
     * raw "Hey Google" trigger only when Voice Match accepts it. Until then the session listens, but what it
     * heard goes nowhere: no model request, no tools, no speech.
     */
    private val voiceMatched = CompletableDeferred<Unit>()
    /** The shell's trigger capture was asked for (once per session, first utterance only). */
    private var triggerAudioTried = false
    private val chipNames = ArrayList<String>()

    private val sessionFocus: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .setOnAudioFocusChangeListener { }
        .build()
    private var focusHeld = false

    init {
        // Keep the phase in step with what the speaker is actually doing during a turn.
        scope.launch {
            speaker.speaking.collect { speaking ->
                if (!turnActive) return@collect
                _state.update {
                    when {
                        speaking && it.phase == SessionPhase.Thinking -> it.copy(phase = SessionPhase.Speaking)
                        !speaking && it.phase == SessionPhase.Speaking -> it.copy(phase = SessionPhase.Thinking)
                        else -> it
                    }
                }
            }
        }
    }

    /**
     * [typed]: debug testing over adb, used as the first utterance instead of the mic; one turn only.
     * [awaitingVoiceMatch]: listen, but act on nothing until [onHotwordConfirmed].
     */
    fun start(entry: Entry, typed: String? = null, awaitingVoiceMatch: Boolean = false) {
        if (started || closed) return
        started = true
        if (!awaitingVoiceMatch) voiceMatched.complete(Unit)
        typedText = typed
        startedTyped = typed != null
        this.entry = entry
        ConvLog.startSession(app, entry.name)
        conversation.start()
        // Warm the prompt cache while the user is still talking, so the first answer starts faster.
        scope.launch(Dispatchers.IO) { runCatching { conversation.await().prewarm() } }
        // The user is mid-sentence after "Hey Google": no chime, listen at once. Media pauses
        // only once the hotword is believable, so a false trigger doesn't stutter the music.
        if (entry != Entry.HOTWORD && typed == null) holdSessionFocus()
        // Smart Turn loads only for a believable session: the side key or a manual open now, "Hey
        // Google" once Voice Match accepts it (false triggers are common).
        if (entry != Entry.HOTWORD && typed == null && prefs.smartTurn) SmartTurn.peek(app)
        _state.value = SessionState(phase = SessionPhase.Listening)
        sessionJob = scope.launch {
            runLoop(
                firstEarcon = if (entry == Entry.HOTWORD) null else Earcon.LISTEN,
                followUp = false,
            )
        }
    }

    /** Google's second stage confirmed the hotword. */
    fun onHotwordConfirmed() {
        voiceMatched.complete(Unit)
        if (prefs.smartTurn) SmartTurn.peek(app)
        if (!closed) holdSessionFocus()
    }

    /** Google's second stage rejected it: close silently if the user hasn't spoken. */
    fun onHotwordRejected() {
        if (closed || userSpoke || turns > 0) return
        stopAll()
        finish()
    }

    /** Mic orb tapped: stop speaking / thinking and listen now. */
    fun interruptAndListen() {
        if (!started || closed || listening) return
        holdSessionFocus()
        resolveUnlock(false)
        speaker.stop()
        conversationInstance?.cancel()
        // The user asked to talk: that restarts the follow-up count.
        followUps = 0
        val old = sessionJob
        old?.cancel()
        sessionJob = scope.launch {
            old?.join()
            runLoop(firstEarcon = Earcon.LISTEN, followUp = true)
        }
    }

    /** Ends the session; [reason] goes to the conversation log so a turn that ended early says why. */
    fun dismiss(reason: String = "dismissed") {
        if (closed) return
        stopAll()
        finish(reason)
    }

    /** Called by the activity once the keyguard is dismissed (or the user cancelled). */
    fun onUnlockResult(unlocked: Boolean) {
        resolveUnlock(unlocked)
    }

    fun release() {
        // Torn down without finishing (the card's activity was destroyed): log it, or the turn just
        // stops in the log with no answer and no end, as when a tool brought another app forward.
        if (!closed) {
            ConvLog.event(
                "session_end", "turns", turns, "follow_ups", followUps,
                "reason", "released", "phase", _state.value.phase.name, "mid_turn", turnActive,
            )
        }
        stopAll()
        closed = true
        releaseSessionFocus()
        scope.cancel()
        listener.release()
        speaker.release()
    }

    // ---- The loop ---------------------------------------------------------------------------

    private sealed interface Heard {
        data class Text(val text: String) : Heard
        data object Quiet : Heard
        data class Error(val message: String) : Heard
    }

    private sealed interface Turn {
        data class Done(val expectsReply: Boolean) : Turn
        data class Error(val message: String) : Turn
    }

    private suspend fun runLoop(firstEarcon: Earcon?, followUp: Boolean) {
        var earcon = firstEarcon
        var isFollowUp = followUp
        var window = FIRST_LISTEN_MS
        try {
            while (true) {
                val typed = typedText
                typedText = null
                val text = if (typed != null) {
                    ConvLog.event("heard", "source", "typed", "text", typed, "raw", typed, "follow_up", isFollowUp)
                    typed
                } else when (val heard = listenOnce(earcon, isFollowUp, window)) {
                    is Heard.Text -> heard.text
                    Heard.Quiet -> {
                        // First listen: close quietly. Follow-up: the soft "done" tone.
                        if (isFollowUp) Earcons.play(app, Earcon.DONE)
                        finish()
                        return
                    }
                    is Heard.Error -> {
                        voiceMatched.await() // an unconfirmed trigger fails without a word
                        return failAndFinish(heard.message)
                    }
                }
                // Nothing said to an unconfirmed trigger is acted on. The activity closes the session if
                // Voice Match rejects it or never answers.
                voiceMatched.await()
                // "No thanks", "that's it", "never mind": done, without another round trip to Claude.
                if (isFollowUp && isDismissal(text)) {
                    debug("follow-up was a dismissal; closing")
                    // A "no thanks" to "Send it?" cancels what was waiting too, or it would stay open to a
                    // yes in the next session for up to two minutes.
                    if (Approvals.current() != null) {
                        Approvals.clear()
                        lol.fucking.phone.core.DraftEvents.cancelledByVoice()
                        ConvLog.event("draft_cancelled", "by", "dismissal")
                    }
                    Earcons.play(app, Earcon.DONE)
                    finish()
                    return
                }
                when (val turn = runTurn(text)) {
                    is Turn.Error -> return failAndFinish(turn.message)
                    is Turn.Done -> {
                        speaker.awaitIdle()
                        if (typedSession) {
                            finish()
                            return
                        }
                        val again = (turn.expectsReply || prefs.continuedConversation) &&
                            followUps < MAX_FOLLOW_UPS
                        if (!again) {
                            if (followUps >= MAX_FOLLOW_UPS) debug("follow-up cap reached; closing")
                            Earcons.play(app, Earcon.DONE)
                            finish()
                            return
                        }
                        followUps++
                        earcon = Earcon.FOLLOW_UP
                        isFollowUp = true
                        window = if (turn.expectsReply) FOLLOW_UP_MS else CONTINUED_MS
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            debug("session failed: ${e.javaClass.simpleName}")
            failAndFinish(friendly(e))
        }
    }

    /** One utterance. Never opens the mic while anything is being spoken. */
    private suspend fun listenOnce(earcon: Earcon?, followUp: Boolean, timeoutMs: Long): Heard {
        speaker.awaitIdle()
        listening = true
        try {
            _state.update {
                it.copy(
                    phase = SessionPhase.Listening,
                    partial = "",
                    level = 0f,
                    expectsReply = followUp && it.expectsReply,
                    error = null,
                )
            }
            if (earcon != null) Earcons.play(app, earcon)
            // After "Hey Google", the recognizer may catch the tail of the hotword itself.
            val stripHotword = entry == Entry.HOTWORD && turns == 0
            var hotwordOnlyRetries = if (stripHotword) 1 else 0
            // One breath: the first utterance after the hotword comes from the shell's capture, which
            // has been recording since the trigger. Follow-ups (and any fallback) use the mic.
            var audio: ParcelFileDescriptor? = null
            if (entry == Entry.HOTWORD && turns == 0 && !followUp && !triggerAudioTried) {
                triggerAudioTried = true
                audio = ShellBridge.openTriggerAudio()
                debug(if (audio != null) "first utterance from the trigger capture" else "no trigger capture; using the mic")
            }
            while (true) {
                var final: String? = null
                var rawFinal = ""
                var turnComplete: Boolean? = null
                var failure: String? = null
                val source = audio
                audio = null
                listener.listen(timeoutMs, source).collect { ev ->
                    when (ev) {
                        ListenEvent.Ready -> Unit
                        is ListenEvent.Level -> _state.update { it.copy(level = ev.value) }
                        is ListenEvent.Partial -> {
                            val shown = if (stripHotword) stripHotword(ev.text) else ev.text.trim()
                            if (shown.isNotEmpty()) {
                                if (!userSpoke) {
                                    userSpoke = true
                                    holdSessionFocus()
                                }
                                _state.update { it.copy(partial = shown) }
                            }
                        }
                        is ListenEvent.Final -> {
                            rawFinal = ev.text.trim()
                            final = if (stripHotword) stripHotword(ev.text) else rawFinal
                            turnComplete = ev.turnComplete
                        }
                        is ListenEvent.Settled -> {
                            // Start Claude on these words now; kept only if the final text matches.
                            val guess = if (stripHotword) stripHotword(ev.text) else ev.text.trim()
                            if (voiceMatched.isCompleted && guess.isNotEmpty() && prefs.hasApiKey && conversation.isCompleted &&
                                !(followUp && isDismissal(guess))
                            ) {
                                conversation.getCompleted().speculate(guess)
                            }
                        }
                        ListenEvent.Silence -> Unit
                        is ListenEvent.Failed -> { failure = ev.message }
                    }
                }
                // Done with the trigger capture whatever happened: the shell stops recording now.
                if (source != null) ShellBridge.stopTriggerAudio()
                val src = if (source != null) "trigger" else "mic"
                failure?.let {
                    ConvLog.event("heard_error", "source", src, "message", it)
                    return Heard.Error(it)
                }
                var text = final
                if (!text.isNullOrBlank()) {
                    userSpoke = true
                    // The recognizer ends a turn after ~1.1 s of quiet, so a pause mid-thought cuts the user
                    // off ("Turn off the..."). When the words plainly aren't finished, keep listening a
                    // little longer, without a chime, and join the rest on. Finished requests never wait.
                    // Smart Turn heard a mid-sentence pause the recognizer ended on anyway: same treatment.
                    if (Utterance.looksUnfinished(text) || turnComplete == false) {
                        ConvLog.event("heard_unfinished", "text", text, "smart_turn", turnComplete == false)
                        val more = listenMore(text)
                        if (!more.isNullOrBlank()) text = "$text $more"
                    }
                    ConvLog.event("heard", "source", src, "text", text, "raw", rawFinal, "follow_up", followUp)
                    return Heard.Text(text)
                }
                ConvLog.event("heard_nothing", "source", src, "raw", rawFinal, "follow_up", followUp)
                // Only the hotword was caught ("Hey Google" ... pause): keep listening, no chime.
                if (rawFinal.isNotEmpty() && hotwordOnlyRetries-- > 0) {
                    _state.update { it.copy(partial = "", level = 0f) }
                    continue
                }
                return Heard.Quiet
            }
        } finally {
            listening = false
            _state.update { it.copy(level = 0f) }
        }
    }

    /** Listens up to [CONTINUE_MS] for the rest of an unfinished utterance; null if nothing more came. */
    private suspend fun listenMore(heardSoFar: String): String? {
        var more: String? = null
        listener.listen(CONTINUE_MS, null).collect { ev ->
            when (ev) {
                is ListenEvent.Level -> _state.update { it.copy(level = ev.value) }
                is ListenEvent.Partial -> if (ev.text.isNotBlank()) _state.update { it.copy(partial = "$heardSoFar ${ev.text.trim()}") }
                is ListenEvent.Final -> more = ev.text.trim()
                else -> Unit
            }
        }
        return more
    }

    private var spokeThisTurn = false

    private suspend fun runTurn(text: String): Turn {
        turns++
        spokeThisTurn = false
        chipNames.clear()
        _state.update {
            it.copy(
                phase = SessionPhase.Thinking,
                partial = "",
                userText = text,
                reply = "",
                chips = emptyList(),
                cards = emptyList(),
                level = 0f,
                escalated = false,
                expectsReply = false,
                error = null,
            )
        }
        if (!prefs.hasApiKey) return Turn.Error(NO_KEY)
        // "Use Claude on the lock screen" off: unlock first, like Gemini's setting.
        if (!prefs.useWhenLocked && toolContext.isLocked() && !toolContext.requestUnlock()) {
            ConvLog.event("locked_out")
            return Turn.Error("Unlock your phone to use Claude.")
        }
        val convo = conversation.await()
        var expectsReply = false
        var failure: String? = null
        turnActive = true
        try {
            convo.send(text).flowOn(Dispatchers.IO).collect { ev ->
                when (ev) {
                    is BrainEvent.TextDelta -> _state.update { it.copy(reply = it.reply + ev.text) }
                    is BrainEvent.Sentence -> {
                        if (!spokeThisTurn) {
                            spokeThisTurn = true
                            ConvLog.event("first_speech", "text", ev.text)
                        }
                        speaker.say(ev.text)
                        _state.update {
                            if (it.phase == SessionPhase.AwaitingUnlock) it
                            else it.copy(phase = SessionPhase.Speaking)
                        }
                    }
                    is BrainEvent.ToolStarted -> {
                        chipNames += ev.name
                        _state.update {
                            it.copy(phase = SessionPhase.Acting, chips = it.chips + Chip(ev.chip))
                        }
                    }
                    is BrainEvent.ToolFinished -> {
                        val chips = _state.value.chips
                        val i = chips.indices.lastOrNull { idx ->
                            chipNames.getOrNull(idx) == ev.name && !chips[idx].done
                        }
                        if (i == null) chipNames += ev.name
                        val chip = Chip(ev.chip, done = true, isError = ev.isError)
                        _state.update { s ->
                            val list = s.chips.toMutableList()
                            if (i != null && i < list.size) list[i] = chip else list += chip
                            s.copy(
                                chips = list,
                                cards = if (ev.card != null) s.cards + ev.card else s.cards,
                                phase = if (speaker.speaking.value) SessionPhase.Speaking else SessionPhase.Thinking,
                            )
                        }
                    }
                    // The smart model redoes the turn: its answer replaces the fast model's text.
                    is BrainEvent.Escalated -> _state.update { it.copy(escalated = true, reply = "") }
                    is BrainEvent.TurnDone -> {
                        ConvLog.event("turn_done", "expects_reply", ev.expectsReply)
                        expectsReply = ev.expectsReply
                        _state.update { it.copy(expectsReply = ev.expectsReply) }
                    }
                    is BrainEvent.Failed -> { failure = ev.message }
                }
            }
        } finally {
            turnActive = false
        }
        failure?.let { return Turn.Error(it) }
        return Turn.Done(expectsReply)
    }

    /** Short spoken error, error tone, card stays up about 3 s, then close. */
    private suspend fun failAndFinish(message: String) {
        turnActive = false
        val shownAt = SystemClock.uptimeMillis()
        val spoken = message.ifBlank { GENERIC_ERROR }
        ConvLog.event("session_error", "spoken", spoken)
        _state.update {
            it.copy(phase = SessionPhase.Error, error = spoken, partial = "", level = 0f)
        }
        // Complete sentences already queued finish first; the error follows them.
        withTimeoutOrNull(DRAIN_MS) { speaker.awaitIdle() }
        speaker.stop()
        Earcons.play(app, Earcon.ERROR)
        speaker.say(spoken)
        withTimeoutOrNull(DRAIN_MS) { speaker.awaitIdle() }
        val left = ERROR_CARD_MS - (SystemClock.uptimeMillis() - shownAt)
        delay(left.coerceAtLeast(MIN_ERROR_TAIL_MS))
        finish()
    }

    // ---- Lifecycle helpers ------------------------------------------------------------------

    private fun stopAll() {
        resolveUnlock(false)
        if (triggerAudioTried) ShellBridge.stopTriggerAudio()
        listener.cancel()
        speaker.stop()
        conversationInstance?.cancel()
        sessionJob?.cancel()
        sessionJob = null
    }

    private fun finish(reason: String = "done") {
        if (closed) return
        closed = true
        if (conversation.isCompleted) conversation.getCompleted().dropSpeculation()
        ConvLog.event(
            "session_end", "turns", turns, "follow_ups", followUps,
            "reason", reason, "phase", _state.value.phase.name, "mid_turn", turnActive,
        )
        turnActive = false
        _state.update { it.copy(phase = SessionPhase.Closing, level = 0f) }
        releaseSessionFocus()
        _finished.tryEmit(Unit)
    }

    /** Pauses other media for the length of the conversation (Gemini does the same). */
    private fun holdSessionFocus() {
        if (focusHeld || closed) return
        focusHeld = true
        runCatching { audio?.requestAudioFocus(sessionFocus) }
    }

    private fun releaseSessionFocus() {
        if (!focusHeld) return
        focusHeld = false
        runCatching { audio?.abandonAudioFocusRequest(sessionFocus) }
        // A spoken "pause" must survive the focus hand-back (players resume on regaining focus).
        val ctx = app
        kotlinx.coroutines.GlobalScope.launch(Dispatchers.Default) { lol.fucking.phone.core.MediaHold.enforce(ctx) }
    }

    // ---- Unlock -----------------------------------------------------------------------------

    @Volatile private var pendingUnlock: CompletableDeferred<Boolean>? = null
    private val unlockMutex = Mutex()

    private fun resolveUnlock(unlocked: Boolean) {
        pendingUnlock?.complete(unlocked)
    }

    private inner class SessionToolContext : ToolContext {
        override val context: Context get() = app
        override val shell: ShellBridge get() = ShellBridge

        override fun isLocked(): Boolean = keyguard?.isDeviceLocked == true

        override suspend fun requestUnlock(): Boolean {
            if (!isLocked()) return true
            return unlockMutex.withLock {
                if (!isLocked()) return@withLock true
                if (closed) return@withLock false
                val waiter = CompletableDeferred<Boolean>()
                pendingUnlock = waiter
                var before = SessionPhase.Acting
                _state.update {
                    before = it.phase
                    it.copy(phase = SessionPhase.AwaitingUnlock)
                }
                unlockChannel.trySend(Unit)
                try {
                    val unlocked = withTimeoutOrNull(UNLOCK_TIMEOUT_MS) { waiter.await() } ?: false
                    unlocked || !isLocked()
                } finally {
                    if (pendingUnlock === waiter) pendingUnlock = null
                    // A request the activity never picked up must not fire later.
                    unlockChannel.tryReceive()
                    val restore = if (before == SessionPhase.AwaitingUnlock) SessionPhase.Acting else before
                    _state.update {
                        if (it.phase == SessionPhase.AwaitingUnlock) it.copy(phase = restore) else it
                    }
                }
            }
        }
    }

    private fun debug(msg: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, msg)
    }

    private companion object {
        const val TAG = "Session"
        const val FIRST_LISTEN_MS = 7_000L
        const val FOLLOW_UP_MS = 7_000L
        const val CONTINUED_MS = 5_000L
        const val ERROR_CARD_MS = 3_000L
        const val MIN_ERROR_TAIL_MS = 600L
        const val DRAIN_MS = 15_000L
        const val UNLOCK_TIMEOUT_MS = 60_000L
        /** Hard safety net against a conversation that never ends. */
        const val MAX_FOLLOW_UPS = 6
        const val NO_KEY = "Add your Anthropic API key in Claude Phone settings."
        const val GENERIC_ERROR = "Sorry, something went wrong."

        private val HOTWORD_PREFIX = Regex(
            """^\s*(?:(?:hey|hay|hi|ok|okay|o\.k\.)[\s,]+)?(?:google|gugle)\b[\s,.!?]*""",
            RegexOption.IGNORE_CASE,
        )

        /** One dismissal phrase; an utterance made only of these (optionally with fillers) ends the session. */
        private const val DISMISSAL_PHRASE =
            "(?:no thank you|no thanks|no|nope|nah|thank you|thanks|that's it|thats it|that's all|thats all|" +
                "stop|never mind|nevermind|cancel|i'm good|im good|i am good|all good|goodbye|good bye|bye|nothing)"
        // Matched against the normalized text below: lowercase letters, apostrophes, single spaces.
        private val DISMISSAL = Regex(
            "^(?:(?:ok|okay|oh|um|uh|well) )?$DISMISSAL_PHRASE(?: (?:and )?$DISMISSAL_PHRASE)*" +
                "(?: (?:claude|google|very much|so much|a lot))?$"
        )
        private val NOT_WORD = Regex("[^a-z' ]+")
        private val SPACES = Regex(" +")

        /** How long to wait for the rest of an unfinished utterance before going on with what was heard. */
        const val CONTINUE_MS = 2_500L

        /** True for a follow-up like "No thanks.", "That's all, thank you", "Never mind". */
        fun isDismissal(text: String): Boolean {
            val norm = text.lowercase()
                .replace('’', '\'')
                .replace(NOT_WORD, " ")
                .replace(SPACES, " ")
                .trim()
            return norm.isNotEmpty() && DISMISSAL.matches(norm)
        }

        fun stripHotword(text: String): String = text.replace(HOTWORD_PREFIX, "").trim()
            .replaceFirstChar { it.uppercaseChar() }

        fun friendly(e: Throwable): String {
            var c: Throwable? = e
            while (c != null) {
                when (c) {
                    is UnknownHostException, is ConnectException ->
                        return "I can't reach Claude right now. Check your connection."
                    is SocketTimeoutException -> return "Claude took too long to answer. Try again."
                    is IOException -> return "I lost the connection to Claude."
                }
                val next: Throwable? = c.cause
                c = if (next === c) null else next
            }
            return GENERIC_ERROR
        }
    }
}
