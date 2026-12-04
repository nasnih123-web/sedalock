package ir.sedalock.app.ml

// SedaLock — AudioUtils (pure audio math).
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است.
//
// توابع خالص، بدون هیچ import از android.* — مستقیم در تست‌های واحد JVM
// (src/test) قابل تست‌اند. همهٔ فرمول‌ها دقیقاً آینهٔ بک‌اند‌اند:
//   rms_energy در apps/backend/app/ml/audio_io.py
//   cosine_similarity و L2-normalize در speaker_verifier.py
//   و voiceprint_enroll.py (میانگین → نرمال‌سازی).

import kotlin.math.sqrt

object AudioUtils {

    const val SAMPLE_RATE = 16000

    /**
     * Root-mean-square energy. Silence -> 0.0f exactly.
     * Mirrors backend rms_energy (float64 mean, then sqrt).
     */
    fun rmsEnergy(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s.toDouble()
        return sqrt(sum / samples.size).toFloat()
    }

    /**
     * L2-normalized copy of [v]. A zero vector normalizes to a zero vector
     * (callers that need a real embedding must reject that case — see
     * SpeakerVerifier, which throws instead of returning it).
     */
    fun l2Normalize(v: FloatArray): FloatArray {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x.toDouble()
        val norm = sqrt(sum)
        if (norm == 0.0) return FloatArray(v.size)
        return FloatArray(v.size) { i -> (v[i] / norm).toFloat() }
    }

    /** L2 norm of [v] (0.0 for an empty or all-zero vector). */
    fun l2Norm(v: FloatArray): Float {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x.toDouble()
        return sqrt(sum).toFloat()
    }

    /**
     * Cosine similarity. Returns 0.0f when either vector has zero norm
     * (mirrors the backend, which returns 0.0 in that case instead of NaN).
     * Requires equal lengths.
     */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) {
            "بردارها هم‌طول نیستند: ${a.size} در برابر ${b.size}"
        }
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            normA += x * x
            normB += y * y
        }
        if (normA == 0.0 || normB == 0.0) return 0f
        return (dot / (sqrt(normA) * sqrt(normB))).toFloat()
    }

    /**
     * Minimal linear-interpolation resampler to 16 kHz mono. Returns a copy
     * when [fromSampleRate] is already 16000. Input must be mono float
     * samples in [-1, 1]. Kept minimal on purpose: the only supported
     * capture path (AudioRecorder) already records at 16 kHz, so this is
     * used only for foreign audio (e.g. a picked file) — not in the
     * hot verify path.
     */
    fun resampleTo16k(samples: FloatArray, fromSampleRate: Int): FloatArray {
        require(fromSampleRate > 0) { "نرخ نمونه‌برداری نامعتبر است: $fromSampleRate" }
        if (samples.isEmpty()) return FloatArray(0)
        if (fromSampleRate == SAMPLE_RATE) return samples.copyOf()
        val outSize = ((samples.size.toLong() * SAMPLE_RATE) / fromSampleRate).toInt()
            .coerceAtLeast(1)
        val ratio = fromSampleRate.toDouble() / SAMPLE_RATE
        return FloatArray(outSize) { i ->
            val pos = i * ratio
            val lo = pos.toInt().coerceIn(0, samples.size - 1)
            val hi = (lo + 1).coerceAtMost(samples.size - 1)
            val frac = (pos - lo).toFloat()
            samples[lo] * (1f - frac) + samples[hi] * frac
        }
    }

    /** PCM16 shorts -> float samples in [-1, 1] (divide by 32768). */
    fun pcm16ToFloat(pcm: ShortArray): FloatArray =
        FloatArray(pcm.size) { i -> pcm[i] / 32768f }
}
