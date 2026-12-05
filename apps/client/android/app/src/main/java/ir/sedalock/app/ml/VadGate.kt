package ir.sedalock.app.ml

// SedaLock — VadGate (Silero VAD v5 via sherpa-onnx).
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است؛
// به‌ویژه سازنده‌های VadModelConfig / SileroVadModelConfig و فیلد
// SpeechSegment.samples باید در همان بیلد تایید شوند.
//
// آینهٔ بک‌اند: apps/backend/app/ml/vad.py
//   * همان مدل silero_vad v5 (فایل v5 با حالت ۱۲۸بعدی — نه فایل v4)،
//     همان آستانهٔ ‏0.5‏ و همان پنجرهٔ ۵۱۲ نمونه‌ای.
//   * تفاوت پیاده‌سازی که باید دانسته شود: بک‌اند فریم‌به‌فریم با
//     onnxruntime خام می‌شمارد (هر فریم گفتار = ‏0.032‏ ثانیه)؛ اینجا
//     segmenter داخلی sherpa همان مدل را اجرا می‌کند و مجموع طول
//     سگمنت‌های گفتاری برگردانده می‌شود. هر دو با آستانهٔ ‏0.5‏ و پنجرهٔ
//     ۵۱۲ کار می‌کنند، پس مدت‌ها تا حد خطای مرزی سگمنت یکی‌اند؛ بازهٔ
//     دروازه (‏1.2‏ تا ‏10.0‏ ثانیه) به‌قدر کافی باز است که این خطا
//     تصمیم را عوض نکند. اگر در تست روی دستگاه اختلاف سیستماتیک دیده
//     شد، کالیبراسیون همان‌جا انجام می‌شود، نه با تغییر آستانهٔ دروازه.

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.atomic.AtomicInteger

class VadGate private constructor(context: Context) : VadEngine {

    private val vad: Vad

    init {
        val modelFile = ModelManager.get(context).vadFile()
        if (!modelFile.isFile) {
            throw IllegalStateException(
                "مدل تشخیص گفتار (Silero VAD) دانلود نشده است؛ " +
                    "نخست دانلود مدل‌ها را کامل کنید",
            )
        }
        val modelConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = modelFile.absolutePath,
                threshold = 0.5f,
                minSilenceDuration = 0.3f,
                minSpeechDuration = 0.25f,
                windowSize = 512,
                maxSpeechDuration = 15.0f,
            ),
            sampleRate = AudioUtils.SAMPLE_RATE,
            numThreads = 1,
        )
        vad = Vad(context.assets, modelConfig)
    }

    /**
     * Total voiced time in seconds for 16 kHz mono float samples.
     * Returns 0.0f for empty input. The Vad is reset before and after
     * each call so calls are independent.
     */
    @Synchronized
    override fun speechDurationSeconds(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        vad.reset()
        try {
            vad.acceptWaveform(samples)
            var voicedSamples = 0L
            voicedSamples += drainSegments()
            vad.flush()
            voicedSamples += drainSegments()
            return voicedSamples.toFloat() / AudioUtils.SAMPLE_RATE
        } finally {
            vad.reset()
        }
    }

    /** Pops every queued speech segment and sums its sample count. */
    private fun drainSegments(): Long {
        var total = 0L
        while (!vad.empty()) {
            val segment = vad.front()
            total += segment.samples.size
            vad.pop()
        }
        return total
    }

    /** Releases the native Vad. After close(), get() builds a new one. */
    @Synchronized
    fun close() {
        vad.release()
        synchronized(VadGate) {
            if (instance === this) instance = null
        }
    }

    companion object {
        private const val TAG = "SedaLockVad"

        /**
         * R2 §4 — how many VadGate instances (i.e. Silero VAD sessions)
         * this process has ever created. The singleton should keep this
         * at 1; a count above 1 is logged as a warning so session churn
         * (close() + re-get()) is visible instead of silent.
         * speechDurationSeconds() itself allocates nothing per call
         * (it reuses the one Vad and sums segment lengths).
         */
        private val creations = AtomicInteger(0)

        @Volatile
        private var instance: VadGate? = null

        fun get(context: Context): VadGate =
            instance ?: synchronized(this) {
                instance ?: VadGate(context).also {
                    instance = it
                    val n = creations.incrementAndGet()
                    if (n > 1) {
                        Log.w(
                            TAG,
                            "VadGate session created $n times in this " +
                                "process — sessions should be created once " +
                                "and reused; check for close()/re-get churn",
                        )
                    }
                }
            }
    }
}
