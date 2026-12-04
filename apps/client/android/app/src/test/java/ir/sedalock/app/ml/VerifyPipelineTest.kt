package ir.sedalock.app.ml

// Unit tests for VerifyPipeline with fake engines.
// Pure JVM (JUnit4): no android.* imports anywhere in the tested paths.
// The fakes count calls so gate ORDER is asserted, not just outcomes:
// a gate that rejects must leave every later gate uncalled.
//
// NOTE: these tests could NOT be run here — this VM has no JVM, no
// Android SDK and no Gradle. They must be run with
//   ./gradlew testDebugUnitTest
// on a machine with the Android SDK.

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifyPipelineTest {

    private class FakeVad(var duration: Float) : VadEngine {
        var calls = 0
        override fun speechDurationSeconds(samples: FloatArray): Float {
            calls++
            return duration
        }
    }

    private class FakeAntiSpoof(var prob: Float) : AntiSpoofEngine {
        var calls = 0
        override fun bonafideProb(samples: FloatArray): Float {
            calls++
            return prob
        }
    }

    private class FakeAsr(var transcript: String) : AsrEngine {
        var calls = 0
        override fun transcribe(samples: FloatArray): String {
            calls++
            return transcript
        }
    }

    private class FakeSpeaker(var embedding: FloatArray) : SpeakerEngine {
        var calls = 0
        override fun extractEmbedding(samples: FloatArray): FloatArray {
            calls++
            return embedding
        }
    }

    private val expectedPhrase = "زیتون یوز شصت و پنج"

    /** Loud 1-second-ish sample: RMS 0.5, well above the 0.01 gate. */
    private fun loudSamples(): FloatArray = FloatArray(16000) { 0.5f }

    /** Quiet sample: all zeros -> RMS 0.0. */
    private fun quietSamples(): FloatArray = FloatArray(16000)

    private fun pipeline(
        vad: FakeVad = FakeVad(3.0f),
        spoof: FakeAntiSpoof = FakeAntiSpoof(0.9f),
        asr: FakeAsr = FakeAsr(expectedPhrase),
        speaker: FakeSpeaker = FakeSpeaker(floatArrayOf(1f, 0f, 0f)),
    ): VerifyPipeline = VerifyPipeline(speaker, vad, spoof, asr, expectedPhrase)

    private val centroid = floatArrayOf(1f, 0f, 0f)

    @Test
    fun `quiet audio stops at TOO_QUIET without calling later gates`() {
        val vad = FakeVad(3.0f)
        val spoof = FakeAntiSpoof(0.9f)
        val asr = FakeAsr(expectedPhrase)
        val speaker = FakeSpeaker(centroid)
        val result = pipeline(vad, spoof, asr, speaker)
            .verify(quietSamples(), centroid, 0.65f)
        assertEquals(VerifyOutcome.TOO_QUIET, result.outcome)
        assertEquals(0.0, result.rms.toDouble(), 0.0)
        assertEquals(0, vad.calls)
        assertEquals(0, spoof.calls)
        assertEquals(0, asr.calls)
        assertEquals(0, speaker.calls)
        assertNull(result.bonafideProb)
        assertNull(result.transcript)
        assertNull(result.cosineScore)
    }

    @Test
    fun `short speech stops at DURATION_INVALID before spoof`() {
        val vad = FakeVad(0.5f)
        val spoof = FakeAntiSpoof(0.9f)
        val asr = FakeAsr(expectedPhrase)
        val speaker = FakeSpeaker(centroid)
        val result = pipeline(vad, spoof, asr, speaker)
            .verify(loudSamples(), centroid, 0.65f)
        assertEquals(VerifyOutcome.DURATION_INVALID, result.outcome)
        assertEquals(0.5, result.speechDurationSeconds.toDouble(), 0.001)
        assertEquals(0, spoof.calls)
        assertEquals(0, asr.calls)
        assertEquals(0, speaker.calls)
    }

    @Test
    fun `long speech stops at DURATION_INVALID before spoof`() {
        val vad = FakeVad(12.0f)
        val spoof = FakeAntiSpoof(0.9f)
        val result = pipeline(vad, spoof).verify(loudSamples(), centroid, 0.65f)
        assertEquals(VerifyOutcome.DURATION_INVALID, result.outcome)
        assertEquals(0, spoof.calls)
    }

    @Test
    fun `spoof rejection precedes phrase check`() {
        val spoof = FakeAntiSpoof(0.3f)
        val asr = FakeAsr(expectedPhrase)
        val speaker = FakeSpeaker(centroid)
        val result = pipeline(spoof = spoof, asr = asr, speaker = speaker)
            .verify(loudSamples(), centroid, 0.65f)
        assertEquals(VerifyOutcome.REJECTED_SPOOF, result.outcome)
        assertEquals(0.3, result.bonafideProb!!.toDouble(), 0.001)
        assertEquals(0, asr.calls)
        assertEquals(0, speaker.calls)
        assertNull(result.transcript)
    }

    @Test
    fun `phrase rejection precedes speaker check`() {
        val asr = FakeAsr("سلام دنیا")
        val speaker = FakeSpeaker(centroid)
        val result = pipeline(asr = asr, speaker = speaker)
            .verify(loudSamples(), centroid, 0.65f)
        assertEquals(VerifyOutcome.REJECTED_PHRASE, result.outcome)
        assertEquals("سلام دنیا", result.transcript)
        assertEquals(0.0, result.phraseSimilarity!!.toDouble(), 0.001)
        assertEquals(0, speaker.calls)
        assertNull(result.cosineScore)
    }

    @Test
    fun `low cosine rejects speaker after all earlier gates pass`() {
        // Orthogonal embedding -> cosine 0.0 < 0.65.
        val speaker = FakeSpeaker(floatArrayOf(0f, 1f, 0f))
        val result = pipeline(speaker = speaker)
            .verify(loudSamples(), centroid, 0.65f)
        assertEquals(VerifyOutcome.REJECTED_SPEAKER, result.outcome)
        assertEquals(0.0, result.cosineScore!!.toDouble(), 0.001)
        assertEquals(expectedPhrase, result.transcript)
        assertEquals(1.0, result.phraseSimilarity!!.toDouble(), 0.001)
        assertEquals(0.9, result.bonafideProb!!.toDouble(), 0.001)
    }

    @Test
    fun `all gates pass returns PASS with every field filled`() {
        val result = pipeline().verify(loudSamples(), centroid, 0.65f)
        assertEquals(VerifyOutcome.PASS, result.outcome)
        assertEquals(0.5, result.rms.toDouble(), 0.001)
        assertEquals(3.0, result.speechDurationSeconds.toDouble(), 0.001)
        assertEquals(0.9, result.bonafideProb!!.toDouble(), 0.001)
        assertEquals(expectedPhrase, result.transcript)
        assertEquals(1.0, result.phraseSimilarity!!.toDouble(), 0.001)
        assertEquals(1.0, result.cosineScore!!.toDouble(), 0.001)
    }

    @Test
    fun `null centroid rejects speaker without crashing and cosine stays null`() {
        val speaker = FakeSpeaker(centroid)
        val result = pipeline(speaker = speaker)
            .verify(loudSamples(), null, 0.65f)
        assertEquals(VerifyOutcome.REJECTED_SPEAKER, result.outcome)
        assertNull(result.cosineScore)
        assertEquals(0, speaker.calls)
        // Earlier gates did run and their values are reported.
        assertEquals(expectedPhrase, result.transcript)
        assertEquals(1.0, result.phraseSimilarity!!.toDouble(), 0.001)
    }

    @Test
    fun `threshold boundary - cosine equal to threshold passes`() {
        // Cosine exactly 1.0 with threshold exactly 1.0f passes: the
        // server rejects only cosine < threshold, never cosine == threshold.
        val result = pipeline().verify(loudSamples(), centroid, 1.0f)
        assertEquals(VerifyOutcome.PASS, result.outcome)
        assertEquals(1.0, result.cosineScore!!.toDouble(), 0.0001)
    }

    @Test
    fun `cosine just below threshold rejects`() {
        // Embedding at ~0.64 cosine to the centroid, threshold 0.65.
        val speaker = FakeSpeaker(floatArrayOf(0.64f, 0.768221f, 0f))
        val result = pipeline(speaker = speaker)
            .verify(loudSamples(), centroid, 0.65f)
        assertEquals(VerifyOutcome.REJECTED_SPEAKER, result.outcome)
    }

    // --- Centroid helpers ---------------------------------------------------

    @Test
    fun `centroid norm is within the sync API window 0_99 to 1_01`() {
        val embeddings = listOf(
            floatArrayOf(1f, 0f, 0f),
            floatArrayOf(0.8f, 0.6f, 0f),
            floatArrayOf(0.6f, 0.8f, 0f),
        )
        val c = VerifyPipeline.computeCentroid(embeddings)
        val norm = AudioUtils.l2Norm(c)
        assertTrue(norm in 0.99f..1.01f)
    }

    @Test
    fun `centroid of identical embeddings equals that embedding`() {
        val emb = floatArrayOf(0.6f, 0.8f, 0f)
        val c = VerifyPipeline.computeCentroid(listOf(emb, emb, emb))
        assertEquals(0.6, c[0].toDouble(), 0.0001)
        assertEquals(0.8, c[1].toDouble(), 0.0001)
        assertEquals(0.0, c[2].toDouble(), 0.0001)
    }

    @Test
    fun `centroid of non-unit embeddings still normalizes to unit norm`() {
        val c = VerifyPipeline.computeCentroid(
            listOf(floatArrayOf(3f, 4f, 0f), floatArrayOf(3f, 4f, 0f)),
        )
        assertEquals(1.0, AudioUtils.l2Norm(c).toDouble(), 0.0001)
    }

    @Test
    fun `intraSpeakerStd of identical embeddings is 0`() {
        val emb = floatArrayOf(0.6f, 0.8f, 0f)
        val std = VerifyPipeline.intraSpeakerStd(
            listOf(emb, emb, emb),
            floatArrayOf(0.6f, 0.8f, 0f),
        )
        assertEquals(0.0, std.toDouble(), 0.0001)
    }

    @Test
    fun `intraSpeakerStd grows when samples disagree`() {
        val centroidVec = floatArrayOf(1f, 0f, 0f)
        val same = VerifyPipeline.intraSpeakerStd(
            listOf(floatArrayOf(1f, 0f, 0f), floatArrayOf(1f, 0f, 0f)),
            centroidVec,
        )
        val spread = VerifyPipeline.intraSpeakerStd(
            listOf(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 1f, 0f)),
            centroidVec,
        )
        assertEquals(0.0, same.toDouble(), 0.0001)
        assertTrue(spread > 0f)
        // distances are {0, 1}: mean 0.5, population std 0.5.
        assertEquals(0.5, spread.toDouble(), 0.001)
    }
}
