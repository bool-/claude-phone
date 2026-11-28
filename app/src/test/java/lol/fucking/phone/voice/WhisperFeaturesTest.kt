package lol.fucking.phone.voice

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * The Kotlin log-mel port against transformers' WhisperFeatureExtractor(chunk_length=8,
 * do_normalize=True). Reference values were computed in Python on this same signal: 3 s of a
 * modulated 220 Hz tone plus 1234.5 Hz, left-padded with zeros to 8 s (as Smart Turn is fed).
 */
class WhisperFeaturesTest {
    @Test
    fun matchesTransformersExtractor() {
        val n = 3 * 16_000
        val audio = FloatArray(WhisperFeatures.N_SAMPLES)
        val pad = WhisperFeatures.N_SAMPLES - n
        for (i in 0 until n) {
            val t = i / 16_000.0
            audio[pad + i] = (0.3 * sin(2 * PI * 220 * t) * (1 + 0.5 * sin(2 * PI * 3 * t)) +
                0.05 * sin(2 * PI * 1234.5 * t)).toFloat()
        }
        val f = WhisperFeatures.compute(audio, pad)
        fun check(mel: Int, frame: Int, expected: Float) =
            assertEquals("mel $mel frame $frame", expected, f[mel * WhisperFeatures.N_FRAMES + frame], 2e-3f)
        check(0, 0, -0.182549f)
        check(0, 400, -0.182549f)
        check(4, 500, 1.598206f)
        check(8, 510, 1.000044f)
        check(8, 650, 0.917297f)
        check(15, 700, 0.079549f)
        check(30, 560, 1.156076f)
        check(45, 610, -0.182549f)
        check(60, 690, -0.182549f)
        check(79, 799, -0.182549f)
        check(2, 499, 0.704270f)
        check(2, 501, 1.000342f)
        assertEquals(-0.070556f, f.average().toFloat(), 1e-3f)
        assertEquals(1.817451f, f.max(), 2e-3f)
    }

    @Test
    fun paddingShortcutMatchesFullComputation() {
        val audio = FloatArray(WhisperFeatures.N_SAMPLES)
        for (i in 100_000 until audio.size) audio[i] = (0.2 * sin(i * 0.05)).toFloat()
        val fast = WhisperFeatures.compute(audio, 100_000)
        val slow = WhisperFeatures.compute(audio, 0)
        assertEquals(0, fast.count { it.isNaN() })
        for (i in fast.indices) assertEquals(slow[i], fast[i], 1e-5f)
    }
}
