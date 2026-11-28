package lol.fucking.phone.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.BuildConfig
import lol.fucking.phone.settings.Prefs
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Text-to-speech with a sentence queue.
 *
 * Sentences queue with QUEUE_ADD so speech starts on the first one while the rest still stream.
 * Sentences said before the engine has finished binding wait and are spoken in order once it is
 * ready. Other audio ducks while anything is queued.
 */
class Speaker(context: Context) {
    private val app = context.applicationContext
    private val prefs = Prefs(app)
    private val audio = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            // A listener of its own: without one, every request from this app shares a client id
            // and abandoning here would also drop the session's focus.
            .setOnAudioFocusChangeListener { }
            .build()

    private val lock = Any()
    private val outstanding = LinkedHashSet<String>()      // guarded by lock
    private val beforeReady = ArrayList<Pair<String, String>>() // guarded by lock
    private var ready = false                                // guarded by lock
    /** First sentence queued while the engine was still binding, or -1 (guarded by lock). */
    private var waitingSince = -1L
    /** The engine failed or timed out; a late successful init revives it unless [released]. */
    @Volatile private var dead = false
    @Volatile private var released = false
    private var focusHeld = false                            // guarded by lock
    private val ids = AtomicLong()

    private val pending = MutableStateFlow(0)
    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private val tts: TextToSpeech = TextToSpeech(app) { status ->
        // The engine may report a bind failure synchronously, before [tts] is assigned: hop.
        main.post { onInit(status) }
    }

    private fun onInit(status: Int) {
        if (released) return
        if (status != TextToSpeech.SUCCESS) {
            debug("TTS init failed: $status")
            dead = true
            clearAll()
            return
        }
        // A slow cold bind may have been given up on; it works now, so speak again.
        if (dead) debug("TTS came up late")
        dead = false
        runCatching { tts.setAudioAttributes(attributes) }
        runCatching { chooseVoice() }
        runCatching { tts.setSpeechRate(prefs.speechRate) }
        tts.setOnUtteranceProgressListener(progress)
        val queued = synchronized(lock) {
            ready = true
            waitingSince = -1L
            beforeReady.toList().also { beforeReady.clear() }
        }
        queued.forEach { (id, text) -> speakNow(id, text) }
    }

    private fun chooseVoice() {
        val voices: Set<Voice> = runCatching { tts.voices }.getOrNull().orEmpty()
        val wanted = prefs.voiceName
        val pick = wanted?.let { name -> voices.firstOrNull { it.name == name && installed(it) } }
            ?: bestUsVoice(voices)
        if (pick == null || tts.setVoice(pick) != TextToSpeech.SUCCESS) {
            tts.setLanguage(Locale.US)
        }
    }

    private fun installed(v: Voice): Boolean =
        !v.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)

    /** Best en-US voice: on-device first (no network latency), then quality, the engine default, latency. */
    private fun bestUsVoice(voices: Set<Voice>): Voice? {
        val defaultName = runCatching { tts.defaultVoice?.name }.getOrNull()
        return voices
            .filter { v ->
                val l = v.locale
                l != null && l.language == "en" && l.country == "US" && installed(v)
            }
            .maxWithOrNull(
                compareBy<Voice>(
                    { !it.isNetworkConnectionRequired },
                    { it.quality },
                    { it.name == defaultName },
                    { -it.latency },
                )
            )
    }

    /** Queue a sentence; returns immediately. */
    fun say(sentence: String) {
        val text = clean(sentence)
        if (text.isEmpty() || dead || lol.fucking.phone.core.TestMode.silent) return
        val id = "u" + ids.incrementAndGet()
        val now = synchronized(lock) {
            outstanding += id
            publishLocked()
            if (ready) true else {
                if (beforeReady.isEmpty()) waitingSince = SystemClock.uptimeMillis()
                beforeReady += id to text
                false
            }
        }
        if (now) speakNow(id, text)
    }

    private fun speakNow(id: String, text: String) {
        val result = runCatching { tts.speak(text, TextToSpeech.QUEUE_ADD, Bundle(), id) }
            .getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) finished(id)
    }

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String?) = finished(utteranceId)
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finished(utteranceId)
        override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = finished(utteranceId)
    }

    private fun finished(id: String?) {
        if (id == null) return
        synchronized(lock) {
            if (outstanding.remove(id)) publishLocked()
        }
    }

    /** Must hold [lock]. Takes ducking focus while anything is queued, gives it back when idle. */
    private fun publishLocked() {
        val n = outstanding.size
        if (n > 0 && !focusHeld) {
            focusHeld = true
            runCatching { audio?.requestAudioFocus(focusRequest) }
        } else if (n == 0 && focusHeld) {
            focusHeld = false
            runCatching { audio?.abandonAudioFocusRequest(focusRequest) }
        }
        pending.value = n
        _speaking.value = n > 0
    }

    /** Suspend until everything queued has been spoken (or [stop] was called). */
    suspend fun awaitIdle() {
        var stalls = 0
        while (pending.value > 0) {
            if (withTimeoutOrNull(WATCHDOG_MS) { pending.first { it == 0 } } != null) return
            // Watchdog: an engine that died or never answers must not hang the session.
            if (dead) return clearAll()
            val (isReady, since) = synchronized(lock) { ready to waitingSince }
            if (!isReady) {
                // Timed from the first sentence that had to wait, not from construction.
                if (since >= 0 && SystemClock.uptimeMillis() - since > INIT_TIMEOUT_MS) {
                    debug("TTS init timed out")
                    dead = true
                    return clearAll()
                }
                continue
            }
            stalls = if (runCatching { tts.isSpeaking }.getOrDefault(false)) 0 else stalls + 1
            if (stalls >= MAX_STALLS) {
                debug("TTS stalled with ${pending.value} queued")
                return stop()
            }
        }
    }

    fun stop() {
        clearAll()
        if (synchronized(lock) { ready } && !dead) runCatching { tts.stop() }
    }

    private fun clearAll() {
        synchronized(lock) {
            outstanding.clear()
            beforeReady.clear()
            waitingSince = -1L
            publishLocked()
        }
    }

    fun release() {
        stop()
        released = true
        dead = true
        runCatching { tts.setOnUtteranceProgressListener(null) }
        runCatching { tts.shutdown() }
    }

    private fun debug(msg: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, msg)
    }

    private companion object {
        const val TAG = "Speaker"
        const val WATCHDOG_MS = 1_000L
        const val MAX_STALLS = 3
        const val INIT_TIMEOUT_MS = 8_000L

        private val LINK = Regex("""\[([^\]]*)]\([^)]*\)""")
        private val MARKS = Regex("""[*`#~|>]+""")
        private val BULLET = Regex("""(?m)^\s*[-•]\s+""")
        private val SPACES = Regex("""\s+""")

        /** Last line of defence: nothing that looks like markdown is ever read out. */
        fun clean(s: String): String = s
            .replace(LINK, "$1")
            .replace(BULLET, "")
            .replace(MARKS, "")
            .replace(SPACES, " ")
            .trim()
    }
}
