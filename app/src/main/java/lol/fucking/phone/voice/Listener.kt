package lol.fucking.phone.voice

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import lol.fucking.phone.BuildConfig
import java.io.IOException
import java.util.Locale
import kotlin.math.log10
import kotlin.math.sqrt

sealed interface ListenEvent {
    data object Ready : ListenEvent
    data class Level(val value: Float) : ListenEvent
    data class Partial(val text: String) : ListenEvent
    data class Final(val text: String) : ListenEvent
    /**
     * The words haven't changed for [SETTLE_MS] while still listening: the user has probably stopped.
     * A hint to start work early; [Final] still follows (or the user keeps talking).
     */
    data class Settled(val text: String) : ListenEvent
    /** Nothing was said before the timeout. */
    data object Silence : ListenEvent
    data class Failed(val message: String) : ListenEvent
}

/**
 * Speech-to-text. One utterance per [listen] call; the flow completes after Final/Silence/Failed.
 *
 * Uses the on-device recognizer when the phone has one (fast, private, partials stream instantly)
 * and falls back to the default recognition service. All recognizer work happens on the main
 * thread, as [SpeechRecognizer] requires; the returned flow can be collected from anywhere.
 *
 * Audio can also come from a stream instead of the mic (the shell's trigger capture: 16 kHz mono
 * PCM 16-bit, see [listen]). The PCM is relayed through a local pipe into the recognizer
 * (RecognizerIntent.EXTRA_AUDIO_SOURCE) so this class sees every sample: it drives the level meter,
 * notices a silenced capture (exact digital zeros), and ends the utterance itself after
 * [STREAM_END_SILENCE_MS] of quiet following speech by closing the recognizer's pipe and calling
 * stopListening, in case the recognizer doesn't endpoint a stream on its own. Any trouble with the
 * stream before words were recognized (the recognizer rejects the source, errors, the capture is
 * silenced or ends early) switches to the normal mic at once, within the same listen.
 */
class Listener(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    // Main thread only.
    private var recognizer: SpeechRecognizer? = null
    private var recognizerOnDevice = false
    private var active: Run? = null

    /**
     * Listens for one utterance. With [audio] (16 kHz mono PCM 16-bit), recognition reads that stream
     * first and falls back to the mic if it can't be used. The Listener owns [audio] and closes it.
     */
    fun listen(timeoutMs: Long = 7_000, audio: ParcelFileDescriptor? = null): Flow<ListenEvent> = callbackFlow {
        active?.abort()
        val run = Run(this, timeoutMs.coerceAtLeast(1_000), audio)
        active = run
        run.begin()
        awaitClose {
            run.dispose()
            if (active === run) active = null
        }
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.Main.immediate)

    /** Stops the current utterance without a result; the flow completes. */
    fun cancel() = onMain { active?.abort() }

    fun release() = onMain {
        active?.abort()
        active = null
        destroyRecognizer()
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun obtainRecognizer(): SpeechRecognizer? {
        recognizer?.let { return it }
        val onDevice = !onDeviceBroken &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(app) }.getOrDefault(false)
        val created = runCatching {
            when {
                onDevice -> SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
                SpeechRecognizer.isRecognitionAvailable(app) -> SpeechRecognizer.createSpeechRecognizer(app)
                else -> null
            }
        }.getOrNull()
        recognizer = created
        recognizerOnDevice = onDevice && created != null
        return created
    }

    private fun destroyRecognizer() {
        recognizer?.let { r ->
            runCatching { r.cancel() }
            runCatching { r.destroy() }
        }
        recognizer = null
    }

    private fun streamIntent(source: ParcelFileDescriptor): Intent = recognizeIntent().apply {
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, source)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, STREAM_SAMPLE_RATE)
    }

    private fun recognizeIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
        putExtra(RecognizerIntent.EXTRA_MASK_OFFENSIVE_WORDS, false)
        // Assistant-style endpointing: end about a second after the user stops talking.
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_100L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
    }

    /** One [listen] call. Main thread only. */
    private inner class Run(
        private val out: ProducerScope<ListenEvent>,
        private val timeoutMs: Long,
        /** Stream source not yet used; null once handed to a relay (or when listening to the mic). */
        private var audio: ParcelFileDescriptor?,
    ) {
        private var done = false
        private var attempt = 0
        private var retries = 0
        private var heardSpeech = false
        private var lastPartial = ""
        private var level = 0f
        private var lastSentLevel = -1f
        /** The stream attempt in progress, if any. */
        private var relay: StreamRelay? = null
        /** Our copy of the read end handed to the recognizer; closed when the attempt ends. */
        private var relayReadEnd: ParcelFileDescriptor? = null
        private var streamAttempt = 0
        private var streamOpenedAt = 0L
        /** The recognizer reports levels itself; relay levels are then not needed. */
        private var recognizerLevels = false

        /** The partial transcript stopped changing: hint that the user is probably done. */
        private val settle = Runnable {
            if (!done && lastPartial.isNotBlank()) send(ListenEvent.Settled(lastPartial))
        }

        /** No speech started before the timeout: Silence. */
        private val timeout = Runnable {
            if (!done && !heardSpeech) {
                recognizer?.let { runCatching { it.cancel() } }
                end(ListenEvent.Silence)
            }
        }

        /** A very long utterance: ask for the final result. */
        private val hardCap = Runnable {
            if (!done) {
                recognizer?.let { runCatching { it.stopListening() } }
                main.postDelayed(resultWatchdog, RESULT_WATCHDOG_MS)
            }
        }

        /** Speech ended but the recognizer never delivered results. */
        private val resultWatchdog = Runnable {
            if (!done) {
                recognizer?.let { runCatching { it.cancel() } }
                end(if (lastPartial.isNotBlank()) ListenEvent.Final(lastPartial) else ListenEvent.Silence)
            }
        }

        fun begin() {
            main.postDelayed(timeout, timeoutMs)
            startAttempt()
        }

        private fun startAttempt() {
            if (done) return
            val r = obtainRecognizer()
                ?: return end(ListenEvent.Failed("Speech recognition isn't available on this phone."))
            val myAttempt = ++attempt
            recognizerLevels = false
            r.setRecognitionListener(Callbacks(myAttempt))
            val source = audio
            if (source != null) {
                audio = null
                if (startStream(r, myAttempt, source)) return
                // Couldn't even start the stream: the mic, with a fresh attempt id.
                return startAttempt()
            }
            val started = runCatching { r.startListening(recognizeIntent()) }
            if (started.isFailure) {
                debug("startListening failed: ${started.exceptionOrNull()?.javaClass?.simpleName}")
                destroyRecognizer()
                retryOr(ListenEvent.Failed("I couldn't start the microphone."))
            }
        }

        /** Relays [source] into the recognizer. False if the stream couldn't be started at all. */
        private fun startStream(r: SpeechRecognizer, myAttempt: Int, source: ParcelFileDescriptor): Boolean {
            val pipe = try {
                ParcelFileDescriptor.createPipe()
            } catch (e: IOException) {
                debug("stream pipe failed: ${e.message}")
                runCatching { source.close() }
                return false
            }
            val relayed = StreamRelay(
                source = source,
                sink = pipe[1],
                onLevel = { db -> main.post { if (live(myAttempt) && !recognizerLevels) onLevel(db) } },
                onFinished = { outcome -> main.post { onStreamFinished(myAttempt, outcome) } },
            )
            relay = relayed
            relayReadEnd = pipe[0]
            streamAttempt = myAttempt
            streamOpenedAt = SystemClock.uptimeMillis()
            relayed.start()
            val started = runCatching { r.startListening(streamIntent(pipe[0])) }
            if (started.isFailure) {
                debug("startListening(stream) failed: ${started.exceptionOrNull()?.javaClass?.simpleName}")
                closeStream()
                destroyRecognizer()
                return false
            }
            debug("listening from the trigger stream")
            return true
        }

        private fun live(id: Int) = !done && id == attempt

        private val streaming: Boolean get() = relay != null && streamAttempt == attempt

        private fun closeStream() {
            relay?.stop()
            relay = null
            relayReadEnd?.let { runCatching { it.close() } }
            relayReadEnd = null
        }

        /** The stream can't be used: listen to the mic instead, right away, in this same listen. */
        private fun fallBackToMic(why: String) {
            if (done) return
            debug("trigger stream unusable ($why): using the mic")
            closeStream()
            destroyRecognizer()
            startAttempt()
        }

        private fun onStreamFinished(id: Int, outcome: StreamRelay.Outcome) {
            if (!live(id)) return
            debug("trigger stream $outcome after ${SystemClock.uptimeMillis() - streamOpenedAt} ms")
            when (outcome) {
                StreamRelay.Outcome.STOPPED -> Unit
                StreamRelay.Outcome.SILENCED ->
                    if (lastPartial.isBlank()) fallBackToMic("silenced capture") else askForResult()
                StreamRelay.Outcome.ENDED_WITHOUT_VOICE ->
                    if (lastPartial.isBlank()) fallBackToMic("ended before any speech") else askForResult()
                // The relay already closed the recognizer's pipe (EOF); make sure it finalizes.
                StreamRelay.Outcome.SPEECH_ENDED, StreamRelay.Outcome.ENDED -> askForResult()
            }
        }

        private fun askForResult() {
            if (done) return
            recognizer?.let { runCatching { it.stopListening() } }
            main.removeCallbacks(hardCap)
            main.removeCallbacks(resultWatchdog)
            main.postDelayed(resultWatchdog, RESULT_WATCHDOG_MS)
        }

        private fun onLevel(rmsdB: Float) {
            // Recognizers report roughly -2 dB (quiet) to 10 dB (loud).
            val target = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            val k = if (target > level) 0.5f else 0.15f
            level += (target - level) * k
            if (kotlin.math.abs(level - lastSentLevel) >= 0.01f) {
                lastSentLevel = level
                send(ListenEvent.Level(level))
            }
        }

        private fun retryOr(failure: ListenEvent) {
            if (lastPartial.isNotBlank()) return end(ListenEvent.Final(lastPartial))
            if (retries < MAX_RETRIES) {
                retries++
                main.postDelayed({ startAttempt() }, RETRY_DELAY_MS)
            } else {
                end(failure)
            }
        }

        private fun send(event: ListenEvent) {
            if (!done) out.trySend(event)
        }

        private fun end(event: ListenEvent) {
            if (done) return
            send(event)
            done = true
            clearTimers()
            releaseStream()
            out.close()
        }

        private fun releaseStream() {
            closeStream()
            audio?.let { runCatching { it.close() } }
            audio = null
        }

        /** Stop with no terminal event (the caller cancelled). */
        fun abort() {
            if (done) return
            done = true
            clearTimers()
            recognizer?.let { runCatching { it.cancel() } }
            releaseStream()
            out.close()
        }

        /** The collector went away. */
        fun dispose() {
            if (!done) {
                done = true
                recognizer?.let { runCatching { it.cancel() } }
            }
            clearTimers()
            releaseStream()
        }

        private fun clearTimers() {
            main.removeCallbacks(timeout)
            main.removeCallbacks(hardCap)
            main.removeCallbacks(resultWatchdog)
            main.removeCallbacks(settle)
        }

        private fun firstText(results: Bundle?): String =
            results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull { it.isNotBlank() }
                ?.trim()
                .orEmpty()

        private fun speechStarted() {
            if (heardSpeech) return
            heardSpeech = true
            main.removeCallbacks(timeout)
            main.postDelayed(hardCap, MAX_UTTERANCE_MS)
        }

        private inner class Callbacks(private val id: Int) : RecognitionListener {
            private val live get() = !done && id == attempt

            override fun onReadyForSpeech(params: Bundle?) {
                if (live) send(ListenEvent.Ready)
            }

            override fun onBeginningOfSpeech() {
                if (live) speechStarted()
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (!live) return
                recognizerLevels = true
                onLevel(rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                if (!live) return
                level = 0f
                lastSentLevel = 0f
                send(ListenEvent.Level(0f))
                main.removeCallbacks(hardCap)
                main.removeCallbacks(resultWatchdog)
                main.postDelayed(resultWatchdog, RESULT_WATCHDOG_MS)
            }

            override fun onError(error: Int) {
                if (!live) return
                debug("recognizer error $error (onDevice=$recognizerOnDevice, stream=$streaming)")
                // The stream failed before any words came back (rejected source, bad format, empty
                // or silenced audio): the mic, immediately. Words already heard end the utterance.
                if (streaming) {
                    if (lastPartial.isNotBlank()) return end(ListenEvent.Final(lastPartial))
                    return fallBackToMic("recognizer error $error")
                }
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        end(if (lastPartial.isNotBlank()) ListenEvent.Final(lastPartial) else ListenEvent.Silence)

                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                    SpeechRecognizer.ERROR_CLIENT,
                    SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> {
                        destroyRecognizer()
                        retryOr(ListenEvent.Failed("I couldn't hear you. Try again."))
                    }

                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                        if (recognizerOnDevice) {
                            // The on-device model for this language isn't downloaded: use the service.
                            onDeviceBroken = true
                            destroyRecognizer()
                            retryOr(ListenEvent.Failed("Speech recognition doesn't support this language."))
                        } else {
                            end(ListenEvent.Failed("Speech recognition doesn't support this language."))
                        }
                    }

                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        end(ListenEvent.Failed("I need microphone access. Open Claude Phone to allow it."))

                    SpeechRecognizer.ERROR_AUDIO -> {
                        destroyRecognizer()
                        retryOr(ListenEvent.Failed("I couldn't use the microphone."))
                    }

                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                    SpeechRecognizer.ERROR_SERVER,
                    SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
                        end(
                            if (lastPartial.isNotBlank()) ListenEvent.Final(lastPartial)
                            else ListenEvent.Failed("I couldn't reach speech recognition. Check your connection.")
                        )

                    else -> {
                        destroyRecognizer()
                        retryOr(ListenEvent.Failed("Sorry, I didn't catch that."))
                    }
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!live) return
                val text = firstText(partialResults)
                if (text.isEmpty() || text == lastPartial) return
                speechStarted()
                lastPartial = text
                send(ListenEvent.Partial(text))
                main.removeCallbacks(settle)
                main.postDelayed(settle, SETTLE_MS)
            }

            override fun onResults(results: Bundle?) {
                if (!live) return
                val text = firstText(results).ifEmpty { lastPartial }
                // A stream that produced no words (noise, or audio the recognizer couldn't use): the
                // user may still be about to talk, so give the mic its turn.
                if (text.isBlank() && streaming) return fallBackToMic("no words in the stream")
                end(if (text.isBlank()) ListenEvent.Silence else ListenEvent.Final(text))
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }
    }

    private fun debug(msg: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, msg)
    }

    private companion object {
        const val TAG = "Listener"
        const val MAX_RETRIES = 1
        const val RETRY_DELAY_MS = 150L
        const val MAX_UTTERANCE_MS = 25_000L
        const val RESULT_WATCHDOG_MS = 4_000L
        const val STREAM_SAMPLE_RATE = 16_000

        /** Set once the on-device recognizer lacks this language; the service is used from then on. */
        @Volatile var onDeviceBroken = false
    }
}

/**
 * How long the words must stay unchanged before [ListenEvent.Settled]. Partials arrive every
 * 100-300 ms while talking; the recognizer itself waits ~1.1 s of silence before its final result.
 */
private const val SETTLE_MS = 350L

/** Quiet after speech that ends a streamed utterance if the recognizer hasn't ended it already. */
private const val STREAM_END_SILENCE_MS = 1_200

/**
 * Copies 16 kHz mono PCM 16-bit from [source] to [sink] (the recognizer's pipe) on its own thread and
 * watches it: level for the meter, digital silence (a silenced capture), and end of speech. Timing is
 * counted in samples, not wall time, because the buffered start of the stream arrives in a burst.
 *
 * End of speech is decided here rather than in the shell: this side sees the same samples the
 * recognizer does, keeps working if the shell is an older build, and can stop the recognizer
 * directly (EOF on its pipe plus stopListening) instead of hoping a closed shell stream reaches it.
 */
private class StreamRelay(
    source: ParcelFileDescriptor,
    sink: ParcelFileDescriptor,
    /** Recognizer-style rms dB (about -2 quiet .. 10 loud), per 20 ms frame. Relay thread. */
    private val onLevel: (Float) -> Unit,
    /** Called once when relaying stops on its own (not after [stop]). Relay thread. */
    private val onFinished: (Outcome) -> Unit,
) {
    enum class Outcome {
        /** Speech, then [STREAM_END_SILENCE_MS] of quiet: the recognizer's pipe was closed. */
        SPEECH_ENDED,
        /** The source ended (12 s cap, rejection, stop) after speech. */
        ENDED,
        /** The source ended before any speech. */
        ENDED_WITHOUT_VOICE,
        /** Only exact zeros: the audio policy silenced the capture. */
        SILENCED,
        /** The recognizer closed its end, or [stop]. */
        STOPPED,
    }

    @Volatile private var stopped = false
    private val input = ParcelFileDescriptor.AutoCloseInputStream(source)
    private val output = ParcelFileDescriptor.AutoCloseOutputStream(sink)

    fun start() {
        Thread({ run() }, "listen-relay").apply { isDaemon = true }.start()
    }

    fun stop() {
        stopped = true
        runCatching { input.close() }
        runCatching { output.close() }
    }

    private fun run() {
        val frame = ByteArray(FRAME_BYTES)
        var totalMs = 0
        var nonZero = false
        var voicedMs = 0
        var heard = false
        var quietMs = 0
        var floor = -1.0
        var outcome = Outcome.STOPPED
        try {
            while (!stopped) {
                var n = 0
                while (n < FRAME_BYTES) {
                    val r = input.read(frame, n, FRAME_BYTES - n)
                    if (r < 0) break
                    n += r
                }
                val eof = n < FRAME_BYTES
                val samples = n / 2
                if (samples > 0) {
                    output.write(frame, 0, samples * 2)
                    var sum = 0.0
                    for (i in 0 until samples) {
                        val v = (frame[2 * i].toInt() and 0xff) or (frame[2 * i + 1].toInt() shl 8)
                        if (v != 0) nonZero = true
                        sum += (v * v).toDouble()
                    }
                    val ms = samples * 1000 / SAMPLE_RATE
                    totalMs += ms
                    val rms = sqrt(sum / samples) / 32768.0
                    val dbfs = if (rms > 0) 20 * log10(rms) else -100.0
                    onLevel(((dbfs + 50.0) * 12.0 / 40.0 - 2.0).toFloat())

                    if (!nonZero && totalMs >= SILENCED_AFTER_MS) {
                        outcome = Outcome.SILENCED
                        break
                    }
                    // Noise floor: drops at once to quieter frames, creeps up slowly.
                    floor = when {
                        floor < 0 -> rms
                        rms < floor -> rms
                        else -> floor + (rms - floor) * 0.01
                    }
                    val voiced = rms > maxOf(floor * 3.0, MIN_SPEECH_RMS)
                    if (!heard) {
                        if (voiced) voicedMs += ms
                        if (voicedMs >= MIN_SPEECH_MS) heard = true
                    } else {
                        quietMs = if (voiced) 0 else quietMs + ms
                        if (quietMs >= STREAM_END_SILENCE_MS) {
                            outcome = Outcome.SPEECH_ENDED
                            break
                        }
                    }
                }
                if (eof) {
                    outcome = if (heard) Outcome.ENDED else Outcome.ENDED_WITHOUT_VOICE
                    break
                }
            }
        } catch (e: IOException) {
            outcome = Outcome.STOPPED
        } finally {
            // EOF for the recognizer; closing the source tells the shell to stop recording.
            runCatching { output.close() }
            runCatching { input.close() }
            java.util.Arrays.fill(frame, 0.toByte())
            if (!stopped) onFinished(outcome)
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_BYTES = 640
        const val SILENCED_AFTER_MS = 500
        const val MIN_SPEECH_MS = 250
        /** About -44 dBFS: below this nothing counts as speech, however quiet the room. */
        const val MIN_SPEECH_RMS = 0.006
    }
}
