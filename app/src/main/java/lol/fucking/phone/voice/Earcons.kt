package lol.fucking.phone.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import lol.fucking.phone.BuildConfig
import java.util.EnumMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

enum class Earcon { LISTEN, FOLLOW_UP, DONE, ERROR }

/**
 * Short synthesized tones (no asset files): soft sine notes with a smooth attack and a bell-like
 * decay, played through a static [AudioTrack] with assistant usage.
 */
object Earcons {
    private const val TAG = "Earcons"
    private const val RATE = 48_000

    private val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private val format: AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
        .setSampleRate(RATE)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .build()

    private val cache = EnumMap<Earcon, FloatArray>(Earcon::class.java)
    private val playing = Mutex()

    /** Plays and suspends until the tone has finished (so the mic doesn't hear it). */
    suspend fun play(context: Context, earcon: Earcon) {
        if (lol.fucking.phone.core.TestMode.silent) return
        withContext(Dispatchers.Default) {
            val pcm = synchronized(cache) { cache.getOrPut(earcon) { synth(earcon) } }
            playing.withLock { playPcm(pcm) }
        }
    }

    private suspend fun playPcm(pcm: FloatArray) {
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 4)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }.getOrElse {
            debug("AudioTrack build failed: ${it.javaClass.simpleName}")
            return
        }
        try {
            val written = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            if (written <= 0 || track.state != AudioTrack.STATE_INITIALIZED) return
            track.play()
            val durationMs = pcm.size * 1_000L / RATE
            val deadline = SystemClock.uptimeMillis() + durationMs + 400
            while (track.playbackHeadPosition < pcm.size && SystemClock.uptimeMillis() < deadline) {
                delay(15)
            }
            // The head position runs a little ahead of the speaker; let the tail clear.
            delay(TAIL_MS)
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private const val TAIL_MS = 60L

    /** One note: start and length in ms, frequency in Hz, relative gain. */
    private class Note(val startMs: Int, val lengthMs: Int, val freq: Double, val gain: Double = 1.0)

    private fun synth(earcon: Earcon): FloatArray = when (earcon) {
        // Two quick rising notes, the second overlapping the first's tail.
        Earcon.LISTEN -> render(
            0.22,
            Note(0, 120, 659.25, 0.85),   // E5
            Note(85, 150, 987.77),        // B5
        )
        // One bright ding with a bell partial.
        Earcon.FOLLOW_UP -> render(
            0.2,
            Note(0, 190, 1318.51),        // E6
        )
        // Soft falling pair, quieter than the others.
        Earcon.DONE -> render(
            0.15,
            Note(0, 110, 987.77),         // B5
            Note(90, 170, 659.25, 0.85),  // E5
        )
        // Two short low blips.
        Earcon.ERROR -> render(
            0.2,
            Note(0, 75, 349.23),          // F4
            Note(125, 85, 293.66),        // D4
        )
    }

    private fun render(peak: Double, vararg notes: Note): FloatArray {
        val totalMs = notes.maxOf { it.startMs + it.lengthMs } + 10
        val out = FloatArray(totalMs * RATE / 1_000)
        val attack = (0.008 * RATE).toInt()
        val release = (0.018 * RATE).toInt()
        for (note in notes) {
            val start = note.startMs * RATE / 1_000
            val length = note.lengthMs * RATE / 1_000
            val decay = 3.2 / (note.lengthMs / 1_000.0)
            val w = 2 * PI * note.freq / RATE
            for (i in 0 until length) {
                val idx = start + i
                if (idx >= out.size) break
                val t = i.toDouble() / RATE
                var env = exp(-decay * t)
                if (i < attack) env *= 0.5 - 0.5 * cos(PI * i / attack)
                val fromEnd = length - 1 - i
                if (fromEnd < release) env *= 0.5 - 0.5 * cos(PI * fromEnd / release)
                // Fundamental plus soft overtones; the third decays faster for a bell-like strike.
                val v = sin(w * i) + 0.16 * sin(2 * w * i) + 0.06 * exp(-decay * 2 * t) * sin(3 * w * i)
                out[idx] += (v * env * note.gain).toFloat()
            }
        }
        var max = 0f
        for (s in out) max = maxOf(max, abs(s))
        if (max > 0f) {
            val scale = (peak / max).toFloat()
            for (i in out.indices) out[i] *= scale
        }
        return out
    }

    private fun debug(msg: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, msg)
    }
}
