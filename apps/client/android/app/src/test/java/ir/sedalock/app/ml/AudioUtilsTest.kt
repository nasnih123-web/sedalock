package ir.sedalock.app.ml

// Unit tests for the pure audio math in AudioUtils.kt.
// Pure JVM (JUnit4): no android.* imports anywhere in the tested paths.
//
// NOTE: these tests could NOT be run here — this VM has no JVM, no
// Android SDK and no Gradle. They must be run with
//   ./gradlew testDebugUnitTest
// on a machine with the Android SDK.

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class AudioUtilsTest {

    @Test
    fun `rms of silence is 0`() {
        assertEquals(0.0, AudioUtils.rmsEnergy(FloatArray(1600)).toDouble(), 0.0)
    }

    @Test
    fun `rms of empty input is 0`() {
        assertEquals(0.0, AudioUtils.rmsEnergy(FloatArray(0)).toDouble(), 0.0)
    }

    @Test
    fun `rms of sine is amplitude over sqrt2`() {
        val amplitude = 0.5f
        val samples = FloatArray(1600) { i ->
            (amplitude * sin(2 * PI * 440 * i / 16000)).toFloat()
        }
        assertEquals(
            (amplitude / sqrt(2.0)).toDouble(),
            AudioUtils.rmsEnergy(samples).toDouble(),
            0.001,
        )
    }

    @Test
    fun `rms of constant signal equals its absolute value`() {
        assertEquals(
            0.25,
            AudioUtils.rmsEnergy(FloatArray(100) { 0.25f }).toDouble(),
            0.0001,
        )
    }

    @Test
    fun `cosine of identical vectors is 1`() {
        val v = floatArrayOf(1f, 2f, 3f)
        assertEquals(1.0, AudioUtils.cosineSimilarity(v, v).toDouble(), 0.0001)
    }

    @Test
    fun `cosine of orthogonal vectors is 0`() {
        val a = floatArrayOf(1f, 0f, 0f)
        val b = floatArrayOf(0f, 1f, 0f)
        assertEquals(0.0, AudioUtils.cosineSimilarity(a, b).toDouble(), 0.0001)
    }

    @Test
    fun `cosine of opposite vectors is minus 1`() {
        val a = floatArrayOf(1f, 2f, 3f)
        val b = floatArrayOf(-1f, -2f, -3f)
        assertEquals(-1.0, AudioUtils.cosineSimilarity(a, b).toDouble(), 0.0001)
    }

    @Test
    fun `cosine with zero vector is 0 not NaN`() {
        val a = floatArrayOf(1f, 2f)
        val z = floatArrayOf(0f, 0f)
        val sim = AudioUtils.cosineSimilarity(a, z)
        assertEquals(0.0, sim.toDouble(), 0.0)
        assertEquals(false, sim.isNaN())
    }

    @Test
    fun `l2Normalize produces unit norm`() {
        val v = AudioUtils.l2Normalize(floatArrayOf(3f, 4f))
        assertEquals(1.0, AudioUtils.l2Norm(v).toDouble(), 0.0001)
        assertEquals(0.6, v[0].toDouble(), 0.0001)
        assertEquals(0.8, v[1].toDouble(), 0.0001)
    }

    @Test
    fun `l2Normalize of zero vector stays zero`() {
        val v = AudioUtils.l2Normalize(floatArrayOf(0f, 0f, 0f))
        assertEquals(0.0, AudioUtils.l2Norm(v).toDouble(), 0.0)
    }

    @Test
    fun `resample 8k to 16k doubles length`() {
        val input = FloatArray(8000) { i -> sin(2 * PI * i / 100).toFloat() }
        val out = AudioUtils.resampleTo16k(input, 8000)
        assertEquals(16000, out.size)
    }

    @Test
    fun `resample at 16k returns equal copy`() {
        val input = floatArrayOf(0.1f, -0.2f, 0.3f)
        val out = AudioUtils.resampleTo16k(input, 16000)
        assertEquals(input.size, out.size)
        for (i in input.indices) assertEquals(input[i].toDouble(), out[i].toDouble(), 0.0)
    }

    @Test
    fun `pcm16 to float scales by 32768`() {
        val out = AudioUtils.pcm16ToFloat(shortArrayOf(16384, -16384, 0))
        assertEquals(0.5, out[0].toDouble(), 0.0001)
        assertEquals(-0.5, out[1].toDouble(), 0.0001)
        assertEquals(0.0, out[2].toDouble(), 0.0)
    }
}
