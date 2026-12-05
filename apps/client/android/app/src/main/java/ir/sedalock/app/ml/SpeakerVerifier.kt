package ir.sedalock.app.ml

// SedaLock — SpeakerVerifier (CAM++ speaker embedding via sherpa-onnx).
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است؛
// به‌ویژه نام‌گذاری‌های API جاوای sherpa-onnx ‏2.0.1‏ باید در همان بیلد
// تایید شوند (سازندهٔ SpeakerEmbeddingExtractorConfig، createStream،
// acceptWaveform، inputFinished، isReady، compute).
//
// آینهٔ بک‌اند: apps/backend/app/ml/speaker_verifier.py
//   * همان مدل CAM++، همان 16 kHz، همان Streaming API نسخهٔ ‏2.x‏ sherpa
//   * بردار خروجی L2-normalized است؛ بردار صفر → خطا (نه بردار جعلی)
//   * cosineSimilarity همان فرمول بک‌اند است (صفر شدن نرم → ‏0.0‏)
//
// Fail-closed: اگر مدل دانلود نشده باشد، get() با IllegalStateException و
// پیام فارسی شکست می‌خورد؛ هیچ‌وقت بردار جعلی یا نمرهٔ ساختگی برنمی‌گردد.

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.util.concurrent.atomic.AtomicInteger

class SpeakerVerifier private constructor(context: Context) : SpeakerEngine {

    private val extractor: SpeakerEmbeddingExtractor

    init {
        val modelFile = ModelManager.get(context).campplusFile()
        if (!modelFile.isFile) {
            throw IllegalStateException(
                "مدل تشخیص گوینده (CAM++) دانلود نشده است؛ " +
                    "نخست دانلود مدل‌ها را کامل کنید",
            )
        }
        val config = SpeakerEmbeddingExtractorConfig(
            model = modelFile.absolutePath,
            numThreads = 1,
            debug = false,
            provider = "cpu",
        )
        extractor = SpeakerEmbeddingExtractor(context.assets, config)
    }

    /**
     * 192-dim L2-normalized embedding of 16 kHz mono float samples.
     * Throws IllegalStateException (Persian message) when the model is not
     * ready, the stream is not ready, the embedding has the wrong size,
     * or its norm is zero.
     */
    @Synchronized
    override fun extractEmbedding(samples: FloatArray): FloatArray {
        require(samples.isNotEmpty()) { "نمونه‌های صوتی خالی است" }
        val stream = extractor.createStream()
        // NOTE: the verified sherpa-onnx 2.0.1 API surface lists release()
        // for the extractor, not for OnlineStream, so no stream release is
        // called here. First Gradle build must confirm whether OnlineStream
        // has release()/close() and, if so, add it in a finally block.
        stream.acceptWaveform(samples, AudioUtils.SAMPLE_RATE)
        stream.inputFinished()
        if (!extractor.isReady(stream)) {
            throw IllegalStateException("استخراج بردار صدا آماده نشد")
        }
        val raw = extractor.compute(stream)
        if (raw.size != EMBEDDING_DIM) {
            throw IllegalStateException(
                "بعد بردار صدا نامعتبر است: ${raw.size} به‌جای $EMBEDDING_DIM",
            )
        }
        val normalized = AudioUtils.l2Normalize(raw)
        if (normalized.all { it == 0f }) {
            throw IllegalStateException("بردار صدا خالی است")
        }
        return normalized
    }

    /** Releases the native extractor. After close(), get() builds a new one. */
    @Synchronized
    fun close() {
        extractor.release()
        synchronized(SpeakerVerifier) {
            if (instance === this) instance = null
        }
    }

    companion object {
        /** CAM++ embedding dimension. */
        const val EMBEDDING_DIM = 192

        /**
         * R1 (2026-12-04, Worker D): backend-vs-device score alignment is
         * NOT_VALIDATED. Backend scores (sherpa-onnx 2.x Python) and
         * on-device scores (this class, sherpa-onnx 2.0.1 Java) come from
         * the same ONNX file but different runtimes, resampling paths and
         * VAD segmentations. They MUST NOT be compared directly, and a
         * backend cosine must never be judged against an on-device
         * threshold (or vice versa) until a backend-vs-device alignment
         * test runs the SAME audio through BOTH stacks and reports the
         * score delta. That test does not exist yet. Never flip this
         * constant without that test.
         */
        const val SCORE_ALIGNMENT_STATUS = "NOT_VALIDATED"

        /**
         * Cosine similarity (companion, so Worker C can call it without an
         * instance). Same formula as the backend: 0.0 when either vector
         * has zero norm, never NaN.
         */
        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float =
            AudioUtils.cosineSimilarity(a, b)

        private const val TAG = "SedaLockSpeaker"

        /**
         * R2 §4 — how many SpeakerVerifier instances (i.e. CAM++
         * extractor sessions) this process has ever created. The
         * singleton should keep this at 1; a count above 1 is logged
         * as a warning so session churn (close() + re-get()) is visible
         * instead of silent. extractEmbedding() still creates one
         * stream per call — that is required by sherpa (streams are
         * single-use inference state); the extractor/session itself is
         * created once and reused.
         */
        private val creations = AtomicInteger(0)

        @Volatile
        private var instance: SpeakerVerifier? = null

        fun get(context: Context): SpeakerVerifier =
            instance ?: synchronized(this) {
                instance ?: SpeakerVerifier(context).also {
                    instance = it
                    val n = creations.incrementAndGet()
                    if (n > 1) {
                        Log.w(
                            TAG,
                            "SpeakerVerifier session created $n times in " +
                                "this process — sessions should be created " +
                                "once and reused; check for close()/re-get churn",
                        )
                    }
                }
            }
    }
}
