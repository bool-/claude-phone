package lol.fucking.phone.shell

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.Arrays
import android.os.Process as OsProcess

/**
 * Records the microphone from the moment "Hey Google" triggers, in the shell process (uid 2000), so
 * the words said in the same breath are kept while the takeover activity and its recognizer start.
 *
 * One [Capture] at a time. It records 16 kHz mono PCM 16-bit into a fixed in-memory buffer for at
 * most [MAX_CAPTURE_MS] after the trigger. [open] hands the app the read end of a pipe that first
 * replays everything buffered since the trigger and then follows the live audio until the app closes
 * it, the time cap passes, or [stop] is called. Nothing is ever written to disk, and the capture stops
 * as soon as nobody needs it (rejection, no reader in time, the reader closing, a new trigger).
 *
 * Audio identity follows scrcpy (server FakeContext / AudioDirectCapture): a Context whose op package
 * and attribution source are `com.android.shell` for this uid, passed to AudioRecord.Builder.setContext,
 * so app-ops attribute the mic to Shell (the privacy indicator shows "Shell" during the capture).
 */
internal class TriggerAudioCapture(private val baseContext: () -> Context?) {

    private val lock = Any()
    private var current: Capture? = null

    /** Last capture's facts for diagnostics (no audio, no personal data). */
    @Volatile var lastSummary: String? = null
        private set

    /** Starts a fresh capture for the trigger at [triggerUptime], replacing any previous one. */
    fun start(triggerUptime: Long) {
        val mode = sourceMode()
        if (mode == MODE_OFF) {
            debug("trigger capture disabled by $OVERRIDE_FILE")
            stop("disabled")
            return
        }
        val fresh = Capture(triggerUptime, mode)
        val old = synchronized(lock) {
            val o = current
            current = fresh
            o
        }
        old?.abort("superseded")
        fresh.begin()
    }

    /** Read end of the replay+live pipe, or null when no capture is active. */
    fun open(): ParcelFileDescriptor? {
        val c = synchronized(lock) { current } ?: return null
        return c.open()
    }

    /** Stops and discards the current capture, if any. */
    fun stop(reason: String) {
        val c = synchronized(lock) {
            val o = current
            current = null
            o
        }
        c?.abort(reason)
    }

    val active: Boolean get() = synchronized(lock) { current?.isLive == true }

    private fun detach(c: Capture) {
        synchronized(lock) { if (current === c) current = null }
    }

    // ------------------------------------------------------------------------------------------

    private inner class Capture(private val triggerUptime: Long, private val mode: String) {
        private val buf = ByteArray(MAX_BYTES)
        private val monitor = Object()
        // Guarded by monitor.
        private var written = 0
        private var ended = false
        private var aborted = false
        private var readerOpened = false
        private var writer: Writer? = null

        val isLive: Boolean get() = synchronized(monitor) { !ended && !aborted }

        fun begin() {
            Thread({ record() }, "trigger-audio").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
            }.start()
        }

        fun open(): ParcelFileDescriptor? {
            val pipe = try {
                ParcelFileDescriptor.createPipe()
            } catch (e: IOException) {
                Log.w(TAG, "trigger audio pipe failed: ${e.message}")
                return null
            }
            val w: Writer
            val previous: Writer?
            synchronized(monitor) {
                if (aborted || (ended && written == 0)) {
                    runCatching { pipe[0].close() }
                    runCatching { pipe[1].close() }
                    return null
                }
                readerOpened = true
                previous = writer
                w = Writer(pipe[1])
                writer = w
                monitor.notifyAll()
            }
            previous?.cancel()
            w.start()
            return pipe[0]
        }

        /** Stop recording, drop the buffer, and end any reader right away. */
        fun abort(reason: String) {
            val w: Writer?
            synchronized(monitor) {
                if (aborted) return
                aborted = true
                w = writer
                writer = null
                monitor.notifyAll()
            }
            w?.cancel()
            debug("trigger capture stopped: $reason")
            detach(this)
            synchronized(monitor) { Arrays.fill(buf, 0.toByte()) }
        }

        private fun record() {
            var record: AudioRecord? = null
            var source = "none"
            var firstFrameAt = -1L
            var nonZero = false
            var zeroWarned = false
            try {
                val created = createRecord(mode) ?: run {
                    Log.w(TAG, "trigger capture: no audio source could be opened")
                    return
                }
                record = created.first
                source = created.second
                if (isAbortedOrDone()) return
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    Log.w(TAG, "trigger capture: $source did not start recording")
                    return
                }
                val chunk = ByteArray(FRAME_BYTES)
                while (true) {
                    val now = SystemClock.uptimeMillis()
                    if (now - triggerUptime >= MAX_CAPTURE_MS) {
                        debug("trigger capture: ${MAX_CAPTURE_MS} ms cap reached")
                        break
                    }
                    synchronized(monitor) {
                        if (aborted) return
                    }
                    if (!readerOpenedSync() && now - triggerUptime >= OPEN_DEADLINE_MS) {
                        debug("trigger capture: nobody opened the stream in ${OPEN_DEADLINE_MS} ms")
                        abort("no reader")
                        return
                    }
                    val n = record.read(chunk, 0, chunk.size)
                    if (n < 0) {
                        Log.w(TAG, "trigger capture: read error $n on $source")
                        break
                    }
                    if (n == 0) continue
                    if (firstFrameAt < 0) {
                        firstFrameAt = SystemClock.uptimeMillis()
                        debug("trigger capture: source=$source firstFrame=${firstFrameAt - triggerUptime}ms after trigger")
                    }
                    if (!nonZero) {
                        for (i in 0 until n) if (chunk[i].toInt() != 0) { nonZero = true; break }
                    }
                    val full = synchronized(monitor) {
                        if (aborted) return
                        val room = MAX_BYTES - written
                        val take = minOf(room, n)
                        System.arraycopy(chunk, 0, buf, written, take)
                        written += take
                        monitor.notifyAll()
                        written >= MAX_BYTES
                    }
                    if (!nonZero && !zeroWarned && bytesWritten() >= SILENCED_CHECK_BYTES) {
                        zeroWarned = true
                        Log.w(TAG, "trigger capture: $source delivers only digital silence (capture silenced?)")
                    }
                    if (full) break
                }
            } catch (t: Throwable) {
                Log.w(TAG, "trigger capture failed on $source: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                record?.let { r ->
                    runCatching { r.stop() }
                    runCatching { r.release() }
                }
                val total = bytesWritten()
                lastSummary = "source=$source" +
                    (if (firstFrameAt >= 0) " firstFrame=${firstFrameAt - triggerUptime}ms" else " noFrames") +
                    " captured=${total / BYTES_PER_MS}ms" + (if (!nonZero && total > 0) " silenced" else "")
                synchronized(monitor) {
                    ended = true
                    monitor.notifyAll()
                }
                // Nobody is reading and nothing more will come: drop it now.
                if (!readerOpenedSync()) abort("recording ended")
            }
        }

        private fun isAbortedOrDone(): Boolean = synchronized(monitor) { aborted }
        private fun readerOpenedSync(): Boolean = synchronized(monitor) { readerOpened }
        private fun bytesWritten(): Int = synchronized(monitor) { written }

        /** Replays the buffer from the start, then follows the live capture. */
        private inner class Writer(private val sink: ParcelFileDescriptor) {
            @Volatile private var cancelled = false
            private val out = ParcelFileDescriptor.AutoCloseOutputStream(sink)

            fun start() {
                Thread({ run() }, "trigger-audio-out").apply { isDaemon = true }.start()
            }

            fun cancel() {
                cancelled = true
                synchronized(monitor) { monitor.notifyAll() }
                // Closing our write end gives the reader EOF; a write blocked on a full pipe fails.
                runCatching { out.close() }
            }

            private fun run() {
                var pos = 0
                val chunk = ByteArray(FRAME_BYTES * 8)
                var readerGone = false
                try {
                    while (!cancelled) {
                        var len: Int
                        synchronized(monitor) {
                            while (!cancelled && !aborted && written <= pos && !ended) monitor.wait(200)
                            if (cancelled || aborted) return
                            len = minOf(written - pos, chunk.size)
                            if (len <= 0 && ended) return
                            if (len > 0) System.arraycopy(buf, pos, chunk, 0, len)
                        }
                        if (len > 0) {
                            out.write(chunk, 0, len)
                            pos += len
                        }
                    }
                } catch (e: IOException) {
                    readerGone = !cancelled
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                } finally {
                    runCatching { out.close() }
                    Arrays.fill(chunk, 0.toByte())
                    val mine = synchronized(monitor) { writer === this@Writer }
                    if (mine) {
                        // The app closed the stream (done listening) or the capture ended: stop.
                        abort(if (readerGone) "reader closed" else "stream finished")
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------

    /** Picks the source chain: an override file (debug lever for device testing) or the default. */
    private fun sourceMode(): String = runCatching {
        if (OVERRIDE_FILE.exists()) OVERRIDE_FILE.readText().trim().lowercase().takeIf { it in MODES }
        else null
    }.getOrNull() ?: MODE_DEFAULT

    private fun createRecord(mode: String): Pair<AudioRecord, String>? {
        val chain = when (mode) {
            MODE_MIC -> listOf(SRC_MIC, SRC_VOICE_RECOGNITION)
            MODE_HOTWORD -> listOf(SRC_HOTWORD, SRC_VOICE_RECOGNITION)
            MODE_LIVE -> listOf(SRC_VOICE_RECOGNITION, SRC_MIC, SRC_HOTWORD)
            // LOOKBACK is refused on the Pixel 10: Google's trusted hotword process owns the single lookback input (maxOpenCount 1)
            // and trying it first cost ~50 ms before the fallback opened.
            else -> listOf(SRC_VOICE_RECOGNITION, SRC_MIC, SRC_HOTWORD)
        }
        val ctx = shellContext()
        for (src in chain) {
            val r = runCatching { build(src, ctx) }
                .onFailure { debug("trigger capture: $src refused: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull() ?: continue
            if (r.state == AudioRecord.STATE_INITIALIZED) return r to src
            debug("trigger capture: $src not initialized")
            runCatching { r.release() }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun build(source: String, ctx: Context?): AudioRecord {
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val builder = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(if (min > 0) 8 * min else 32 * FRAME_BYTES)
        if (ctx != null) builder.setContext(ctx)
        when (source) {
            SRC_LOOKBACK -> {
                // The Pixel's "hotword-lookback-capture" stream: AudioRecord.Builder
                // .setRequestHotwordLookbackStream (system API, needs CAPTURE_AUDIO_HOTWORD, which shell
                // holds) opens a separate HAL stream that starts with audio buffered BEFORE it was
                // opened, so the ~200 ms it takes to start no longer clips the first syllable. It does
                // not touch Google's own sound-trigger session. The builder forces the source itself.
                AudioRecord.Builder::class.java
                    .getMethod("setRequestHotwordLookbackStream", Boolean::class.javaPrimitiveType)
                    .invoke(builder, true)
            }
            SRC_VOICE_RECOGNITION -> builder.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            SRC_MIC -> builder.setAudioSource(MediaRecorder.AudioSource.MIC)
            SRC_HOTWORD -> {
                // AUDIO_SOURCE_HOTWORD (1999) is only reachable through hidden system APIs; shell holds
                // CAPTURE_AUDIO_HOTWORD. On Android 17 the preset setter lives on
                // AudioAttributes.Builder (AudioRecord.Builder has no setInternalCapturePreset), and
                // the attributes go in with AudioRecord.Builder.setAudioAttributes. Measured: it starts
                // no sooner than VOICE_RECOGNITION (~260 ms vs ~215 ms), so it stays a fallback.
                val attrsBuilder = android.media.AudioAttributes.Builder()
                android.media.AudioAttributes.Builder::class.java
                    .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
                    .invoke(attrsBuilder, AUDIO_SOURCE_HOTWORD)
                AudioRecord.Builder::class.java
                    .getMethod("setAudioAttributes", android.media.AudioAttributes::class.java)
                    .invoke(builder, attrsBuilder.build())
            }
        }
        // Never block other captures (Google's own recognizer, ours) from sharing the mic.
        runCatching { builder.setPrivacySensitive(false) }
        return builder.build()
    }

    /** scrcpy's FakeContext: op package and attribution source are com.android.shell for this uid. */
    private fun shellContext(): Context? {
        val base = baseContext() ?: systemContext() ?: return null
        return ShellIdentityContext(base)
    }

    private class ShellIdentityContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = SHELL_PACKAGE
        override fun getOpPackageName(): String = SHELL_PACKAGE
        override fun getAttributionTag(): String? = null
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(OsProcess.myUid()).setPackageName(SHELL_PACKAGE).build()
        override fun getApplicationContext(): Context = this
        override fun getDeviceId(): Int = 0
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun systemContext(): Context? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("currentActivityThread").invoke(null)
            ?: at.getMethod("systemMain").invoke(null)
        at.getMethod("getSystemContext").invoke(thread) as? Context
    }.getOrNull()

    private fun debug(msg: String) {
        if (DEBUG) Log.d(TAG, msg)
    }

    companion object {
        private const val TAG = "TriggerAudio"
        private val DEBUG: Boolean = runCatching { lol.fucking.phone.BuildConfig.DEBUG }.getOrDefault(false)

        const val SAMPLE_RATE = 16_000
        private const val BYTES_PER_MS = SAMPLE_RATE * 2 / 1000
        /** 20 ms of 16 kHz mono 16-bit. */
        private const val FRAME_BYTES = 640
        const val MAX_CAPTURE_MS = 12_000L
        private const val MAX_BYTES = (MAX_CAPTURE_MS * BYTES_PER_MS).toInt() + FRAME_BYTES
        /** The app must open the stream this soon after the trigger, or the capture stops. */
        private const val OPEN_DEADLINE_MS = 5_000L
        /** 0.5 s of exact zeros means the audio policy silenced this capture. */
        private const val SILENCED_CHECK_BYTES = 500 * BYTES_PER_MS

        private const val SHELL_PACKAGE = "com.android.shell"
        private const val AUDIO_SOURCE_HOTWORD = 1999

        private const val SRC_VOICE_RECOGNITION = "VOICE_RECOGNITION"
        private const val SRC_MIC = "MIC"
        private const val SRC_HOTWORD = "HOTWORD"
        private const val SRC_LOOKBACK = "LOOKBACK"

        /**
         * Device-testing lever, written over adb (`echo live > ...`): "vr" (default chain
         * LOOKBACK -> VOICE_RECOGNITION -> MIC -> HOTWORD), "live" (no lookback), "mic",
         * "hotword" (privileged preset first), "off".
         */
        private val OVERRIDE_FILE = File("/data/local/tmp/lol.fucking.phone/trigger_source")
        private const val MODE_DEFAULT = "vr"
        private const val MODE_LIVE = "live"
        private const val MODE_MIC = "mic"
        private const val MODE_HOTWORD = "hotword"
        private const val MODE_OFF = "off"
        private val MODES = setOf(MODE_DEFAULT, MODE_LIVE, MODE_MIC, MODE_HOTWORD, MODE_OFF)
    }
}
