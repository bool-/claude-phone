package lol.fucking.phone.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Whisper log-mel features, matching `WhisperFeatureExtractor(chunk_length=8)` called with
 * `do_normalize=True` on 8 s of 16 kHz audio (checked against transformers to about 1e-5):
 * zero-mean unit-variance waveform, reflect-padded centered STFT (n_fft 400, hop 160, periodic Hann),
 * power spectrum, 80 Slaney mel filters 0-8 kHz, last frame dropped, log10 clamped to max - 8,
 * then (x + 4) / 4. Output is [mel][frame] row-major, 80 x 800.
 */
internal object WhisperFeatures {
    const val SAMPLE_RATE = 16_000
    const val N_SAMPLES = 8 * SAMPLE_RATE
    const val N_MELS = 80
    const val N_FRAMES = 800
    private const val N_FFT = 400
    private const val HOP = 160
    private const val BINS = N_FFT / 2 + 1

    private val window = FloatArray(N_FFT) { (0.5 - 0.5 * cos(2 * PI * it / N_FFT)).toFloat() }
    private val cosTable = FloatArray(BINS * N_FFT)
    private val sinTable = FloatArray(BINS * N_FFT)

    /** Mel filters, sparse: weights for bins [melStart[m], melStart[m] + melWeights[m].size). */
    private val melStart = IntArray(N_MELS)
    private val melWeights = arrayOfNulls<FloatArray>(N_MELS)

    // Slaney mel scale, as transformers' mel_filter_bank(norm="slaney", mel_scale="slaney").
    private val LOG_STEP = ln(6.4) / 27.0
    private fun hzToMel(f: Double): Double = if (f >= 1000.0) 15.0 + ln(f / 1000.0) / LOG_STEP else 3.0 * f / 200.0
    private fun melToHz(m: Double): Double = if (m >= 15.0) 1000.0 * exp(LOG_STEP * (m - 15.0)) else 200.0 * m / 3.0

    private fun buildMelFilters() {
        val fftFreqs = DoubleArray(BINS) { it * (SAMPLE_RATE / 2.0) / (BINS - 1) }
        val lo = hzToMel(0.0)
        val hi = hzToMel(SAMPLE_RATE / 2.0)
        val pts = DoubleArray(N_MELS + 2) { melToHz(lo + (hi - lo) * it / (N_MELS + 1)) }
        for (m in 0 until N_MELS) {
            val enorm = 2.0 / (pts[m + 2] - pts[m])
            val w = DoubleArray(BINS)
            for (k in 0 until BINS) {
                val down = (fftFreqs[k] - pts[m]) / (pts[m + 1] - pts[m])
                val up = (pts[m + 2] - fftFreqs[k]) / (pts[m + 2] - pts[m + 1])
                w[k] = max(0.0, min(down, up)) * enorm
            }
            val first = w.indexOfFirst { it > 0 }.coerceAtLeast(0)
            val last = w.indexOfLast { it > 0 }.coerceAtLeast(first)
            melStart[m] = first
            melWeights[m] = FloatArray(last - first + 1) { w[first + it].toFloat() }
        }
    }

    // After LOG_STEP: Kotlin runs initializers in order.
    init {
        for (k in 0 until BINS) for (n in 0 until N_FFT) {
            val a = 2 * PI * ((k.toLong() * n) % N_FFT) / N_FFT
            cosTable[k * N_FFT + n] = cos(a).toFloat()
            sinTable[k * N_FFT + n] = sin(a).toFloat()
        }
        buildMelFilters()
    }

    /**
     * [audio]: exactly [N_SAMPLES] samples in [-1, 1], the turn at the end and zeros in front.
     * [leadingZeros]: how many of those front samples are padding; frames made only of padding are
     * all the same after normalization, so one is computed and reused (most of the 8 s, usually).
     */
    fun compute(audio: FloatArray, leadingZeros: Int): FloatArray {
        require(audio.size == N_SAMPLES)
        var sum = 0.0
        for (v in audio) sum += v
        val mean = sum / N_SAMPLES
        var sq = 0.0
        for (v in audio) { val d = v - mean; sq += d * d }
        val scale = 1.0 / sqrt(sq / N_SAMPLES + 1e-7)
        val x = FloatArray(N_SAMPLES) { ((audio[it] - mean) * scale).toFloat() }

        val out = FloatArray(N_MELS * N_FRAMES)
        val frame = FloatArray(N_FFT)
        val power = FloatArray(BINS)
        var padMel: FloatArray? = null
        var maxLog = -Float.MAX_VALUE
        val melFrame = FloatArray(N_MELS)
        for (t in 0 until N_FRAMES) {
            val start = t * HOP - N_FFT / 2
            val allPadding = max(-start, start + N_FFT - 1) < leadingZeros && start + N_FFT - 1 < N_SAMPLES
            val cached = padMel
            if (allPadding && cached != null) {
                for (m in 0 until N_MELS) out[m * N_FRAMES + t] = cached[m]
                continue
            }
            for (n in 0 until N_FFT) {
                var j = start + n
                if (j < 0) j = -j else if (j >= N_SAMPLES) j = 2 * N_SAMPLES - 2 - j
                frame[n] = x[j] * window[n]
            }
            for (k in 0 until BINS) {
                var re = 0f
                var im = 0f
                val base = k * N_FFT
                for (n in 0 until N_FFT) {
                    re += frame[n] * cosTable[base + n]
                    im += frame[n] * sinTable[base + n]
                }
                power[k] = re * re + im * im
            }
            for (m in 0 until N_MELS) {
                val w = melWeights[m]!!
                val s = melStart[m]
                var acc = 0f
                for (i in w.indices) acc += w[i] * power[s + i]
                val lg = log10(max(acc, 1e-10f))
                melFrame[m] = lg
                out[m * N_FRAMES + t] = lg
                if (lg > maxLog) maxLog = lg
            }
            if (allPadding) padMel = melFrame.copyOf()
        }
        val floor = maxLog - 8f
        for (i in out.indices) out[i] = (max(out[i], floor) + 4f) / 4f
        return out
    }
}

/**
 * Pipecat's Smart Turn v3.2 (BSD-2-Clause, see THIRD_PARTY_NOTICES): a small audio model that says
 * whether the speaker has finished their turn. Fed the last 8 s of the turn during a pause; above
 * [COMPLETE] means done. Loaded on first use during a session and closed again after [IDLE_CLOSE_MS]
 * unused, so nothing of it runs or stays loaded between sessions.
 */
internal class SmartTurn private constructor(private val env: OrtEnvironment, private val session: OrtSession) {

    class Verdict(val probability: Float, val featureMs: Long, val inferMs: Long) {
        val complete: Boolean get() = probability > COMPLETE
    }

    /** [pcm]: 16 kHz mono 16-bit samples of the turn so far, oldest first; the last 8 s are used. */
    fun check(pcm: ShortArray, count: Int): Verdict {
        val t0 = SystemClock.elapsedRealtime()
        val n = min(count, WhisperFeatures.N_SAMPLES)
        val audio = FloatArray(WhisperFeatures.N_SAMPLES)
        val pad = WhisperFeatures.N_SAMPLES - n
        for (i in 0 until n) audio[pad + i] = pcm[count - n + i] / 32768f
        val features = WhisperFeatures.compute(audio, pad)
        val t1 = SystemClock.elapsedRealtime()
        val p = synchronized(this) {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(features), longArrayOf(1, 80, 800)).use { input ->
                session.run(mapOf(INPUT to input)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    (result[0].value as Array<FloatArray>)[0][0]
                }
            }
        }
        return Verdict(p, t1 - t0, SystemClock.elapsedRealtime() - t1)
    }

    private fun close() {
        runCatching { session.close() }
    }

    companion object {
        private const val TAG = "SmartTurn"
        private const val ASSET = "smart_turn/smart-turn-v3.2-cpu.onnx"
        private const val INPUT = "input_features"
        const val COMPLETE = 0.5f
        private const val IDLE_CLOSE_MS = 5 * 60_000L

        private val lock = Any()
        @Volatile private var instance: SmartTurn? = null
        @Volatile private var failed = false
        @Volatile private var lastUsed = 0L
        private var idleThread: HandlerThread? = null
        private var idle: Handler? = null

        /** The model if it's loaded, without loading it. */
        fun loaded(): SmartTurn? = instance?.also { lastUsed = SystemClock.elapsedRealtime() }

        /** The loaded model, or null if it isn't loaded yet; starts loading in the background. */
        fun peek(context: Context): SmartTurn? {
            lastUsed = SystemClock.elapsedRealtime()
            instance?.let { return it }
            if (!failed) Thread({ load(context.applicationContext) }, "smart-turn-load").apply { isDaemon = true }.start()
            return null
        }

        /** Loads the model (blocking, about 100-300 ms), or returns it if already loaded. */
        fun load(context: Context): SmartTurn? {
            lastUsed = SystemClock.elapsedRealtime()
            synchronized(lock) {
                instance?.let { return it }
                if (failed) return null
                return try {
                    val t0 = SystemClock.elapsedRealtime()
                    val bytes = context.assets.open(ASSET).use { it.readBytes() }
                    val env = OrtEnvironment.getEnvironment()
                    // No usage telemetry to Microsoft (its Android uploader is also removed in the manifest).
                    env.setTelemetry(false)
                    val opts = OrtSession.SessionOptions().apply {
                        setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                        setInterOpNumThreads(1)
                        setIntraOpNumThreads(2)
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    }
                    SmartTurn(env, env.createSession(bytes, opts)).also {
                        // One throwaway check: the first run is ~6x slower (JIT, ORT allocations), and it
                        // should be paid here, while the user is still talking, not at their first pause.
                        runCatching { it.check(ShortArray(16_000), 16_000) }
                        instance = it
                        Log.i(TAG, "loaded in ${SystemClock.elapsedRealtime() - t0} ms")
                        scheduleIdleClose()
                    }
                } catch (t: Throwable) {
                    failed = true
                    Log.w(TAG, "load failed: ${t.javaClass.simpleName}: ${t.message}")
                    null
                }
            }
        }

        /** Debug bench: logs load time, then the verdict on [wav] whole and cut at 25/50/75%. */
        fun bench(context: Context, wav: java.io.File) {
            val t0 = SystemClock.elapsedRealtime()
            val model = load(context) ?: return run { Log.w(TAG, "bench: no model") }
            Log.i(TAG, "bench: ready ${SystemClock.elapsedRealtime() - t0} ms")
            val bytes = runCatching { wav.readBytes() }.getOrElse { return run { Log.w(TAG, "bench: can't read $wav") } }
            // PCM 16-bit mono 16 kHz: samples follow the "data" chunk header, wherever it sits.
            val data = (0 until bytes.size - 8).firstOrNull {
                bytes[it] == 'd'.code.toByte() && bytes[it + 1] == 'a'.code.toByte() &&
                    bytes[it + 2] == 't'.code.toByte() && bytes[it + 3] == 'a'.code.toByte()
            }?.plus(8) ?: return run { Log.w(TAG, "bench: no data chunk in $wav") }
            val n = (bytes.size - data) / 2
            val pcm = ShortArray(n) { ((bytes[data + 2 * it].toInt() and 0xff) or (bytes[data + 1 + 2 * it].toInt() shl 8)).toShort() }
            for (frac in listOf(1.0, 0.75, 0.5, 0.25)) {
                val count = (n * frac).toInt()
                repeat(2) { run ->
                    val v = model.check(pcm, count)
                    Log.i(TAG, "bench: ${(frac * 100).toInt()}% (${count / 16} ms) p=${"%.4f".format(java.util.Locale.US, v.probability)} " +
                        "features=${v.featureMs} ms infer=${v.inferMs} ms${if (run == 0) " (first)" else ""}")
                }
            }
        }

        private fun scheduleIdleClose() {
            val h = idle ?: HandlerThread("smart-turn-idle").also { it.start(); idleThread = it }.let { Handler(it.looper) }.also { idle = it }
            h.removeCallbacksAndMessages(null)
            h.postDelayed(object : Runnable {
                override fun run() {
                    val quiet = SystemClock.elapsedRealtime() - lastUsed
                    if (quiet < IDLE_CLOSE_MS) {
                        h.postDelayed(this, IDLE_CLOSE_MS - quiet)
                        return
                    }
                    synchronized(lock) {
                        instance?.let { synchronized(it) { it.close() } }
                        instance = null
                    }
                    Log.i(TAG, "closed after ${quiet / 1000} s unused")
                }
            }, IDLE_CLOSE_MS)
        }
    }
}
