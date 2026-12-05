package ir.sedalock.app.ml

// SedaLock — AntiSpoof (AASIST-L via raw ONNX Runtime).
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است؛
// به‌ویژه API جاوای onnxruntime-android ‏1.32.0‏ باید در همان بیلد تایید
// شود: OrtEnvironment.getEnvironment، createSession، getInputNames،
// getInputInfo/TensorInfo، OnnxTensor.createTensor، session.run، و شکل
// مقدار خروجی (FloatArray در برابر Array<FloatArray>).
//
// چرا ORT خام؟ sherpa-onnx هیچ API ضدجعل ندارد. AASIST-L مستقیم روی
// ONNX Runtime اجرا می‌شود.
//
// آینهٔ بک‌اند: apps/backend/app/ml/anti_spoof.py
//   * ورودی دقیقاً ‏64600‏ نمونه (≈‏4.04‏ ثانیه در 16 kHz): کوتاه‌تر
//     با صفر در انتها pad می‌شود، بلندتر بریده می‌شود. اگر شکل ورودی
//     گراف عدد ثابتی غیر از این بدهد، همان عدد خوانده می‌شود (مثل
//     بک‌اند)؛ وگرنه ‏64600‏.
//   * خروجی دو حالته: ‎(2,)‎ یعنی ‎[spoof, bonafide]‎ و احتمال bonafide
//     همان softmax(logits)[1] است؛ ‎(1,)‎ یعنی یک logit که با sigmoid
//     به احتمال تبدیل می‌شود. هر شکل دیگری → خطا.
//   * Fail-closed مطلق: هر خطای ORT (مدل خراب، ورودی بد، اجرا ناموفق)
//     به‌صورت IllegalStateException با پیام فارسی بالا می‌آید و هرگز
//     نمرهٔ قبولی برنمی‌گردد. هیچ مسیر کدی در این فایل مقدار پیش‌فرض
//     «گذر» تولید نمی‌کند.
//
// ANTI_SPOOF_UNAVAILABLE (R1): وقتی مدل غایب/در دسترس نباشد، سازنده
// (فایل مدل نیست) یا bonafideProb (خطای ORT) با
// IllegalStateException شکست می‌خورد؛ VerifyPipeline آن را بالا
// می‌فرستد و GuardService.verifySegment آن را می‌گیرد، سگمنت را
// می‌اندازد و هرگز قفل نمی‌کند (fail-closed). عمداً هیچ مقدار
// VerifyOutcome برای این حالت نیست — افزودنش `when` جامع
// GuardService را می‌شکند؛ مسیر استثنا همان سیگنال
// ANTI_SPOOF_UNAVAILABLE در سمت دستگاه است. سمت سرور خطای صریح
// 503 با همان کد را برمی‌گرداند (lock_pipeline.py دروازهٔ ۲).
//
// دامنه: AASIST-L زنده‌بودن در برابر بازپخش/سنتز را زیر همین مدل
// می‌سنجد؛ این «مقاومت کامل در برابر دیپ‌فیک» نیست و چنین ادعایی
// در این کد نیست و بدون ارزیابی روی مجموعهٔ جعل نباید اضافه شود.
//
// R2 §4 (working tree only, NOT_VERIFIED — no Android SDK in this VM):
// reused ONNX input buffer (no 258 KB allocation per call) + a
// session-creation counter that warns if the ORT session is ever
// created more than once per process. The singleton itself was already
// correct (double-checked locking); the counter only makes churn
// visible. Gate logic, thresholds and fail-closed behaviour unchanged.

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.exp

class AntiSpoof private constructor(context: Context) : AntiSpoofEngine {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String

    /** Fixed input length the model expects (64600 unless the graph says otherwise). */
    val expectedLen: Int

    /**
     * R2 §4 — reused AASIST input buffer (expectedLen floats ≈ 258 KB).
     * Allocated once in init; bonafideProb() is @Synchronized, so reuse
     * is safe, and the tensor is created + run inside the same call
     * (FloatBuffer.wrap + session.run read the buffer synchronously
     * before bonafideProb returns). Previously every call allocated a
     * fresh 64,600-float array.
     */
    private val inputBuffer: FloatArray

    init {
        val modelFile = ModelManager.get(context).antiSpoofFile()
        if (!modelFile.isFile) {
            throw IllegalStateException(
                "مدل ضدجعل (AASIST-L) دانلود نشده است؛ " +
                    "نخست دانلود مدل‌ها را کامل کنید",
            )
        }
        val options = OrtSession.SessionOptions()
        try {
            session = env.createSession(modelFile.absolutePath, options)
        } catch (e: OrtException) {
            options.close()
            throw IllegalStateException(
                "بارگذاری مدل ضدجعل ناموفق شد؛ بررسی ضدجعل در دسترس نیست",
                e,
            )
        }
        inputName = try {
            session.inputNames.first()
        } catch (e: Exception) {
            session.close()
            throw IllegalStateException(
                "مدل ضدجعل ورودی معتبری ندارد",
                e,
            )
        }
        expectedLen = readExpectedLenOrDefault()
        inputBuffer = FloatArray(expectedLen)
    }

    /**
     * Bonafide probability in [0, 1] for 16 kHz mono float samples.
     * The input is padded with trailing zeros / truncated to [expectedLen]
     * exactly like the backend. Any ORT failure throws
     * IllegalStateException (fail closed — never a passing score).
     */
    @Synchronized
    override fun bonafideProb(samples: FloatArray): Float {
        // R2 §4 — fill the reused buffer instead of allocating a new
        // FloatArray(expectedLen) per call: copy the head, zero the
        // tail (a previous longer sample must not leak into this one).
        val n = minOf(samples.size, expectedLen)
        samples.copyInto(inputBuffer, destinationOffset = 0, startIndex = 0, endIndex = n)
        inputBuffer.fill(0f, fromIndex = n, toIndex = expectedLen)
        try {
            val inputTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(inputBuffer),
                longArrayOf(1, expectedLen.toLong()),
            )
            inputTensor.use { tensor ->
                val results = session.run(mapOf(inputName to tensor))
                results.use { result ->
                    return logitsToBonafideProb(result[0].value)
                }
            }
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: OrtException) {
            throw IllegalStateException(
                "خطا در اجرای مدل ضدجعل؛ صدا به‌عنوان نامعتبر رد شد",
                e,
            )
        } catch (e: Exception) {
            throw IllegalStateException(
                "خطا در اجرای مدل ضدجعل؛ صدا به‌عنوان نامعتبر رد شد",
                e,
            )
        }
    }

    /**
     * Reads the fixed last input dimension from the graph when it is a
     * positive integer; falls back to [DEFAULT_EXPECTED_LEN] (64600) like
     * the backend when the shape is dynamic or unreadable.
     */
    private fun readExpectedLenOrDefault(): Int {
        return try {
            val info = session.getInputInfo()[inputName]?.info
            if (info is TensorInfo) {
                val shape = info.shape
                if (shape.isNotEmpty()) {
                    val last = shape.last()
                    if (last > 0) return last.toInt()
                }
            }
            DEFAULT_EXPECTED_LEN
        } catch (_: Exception) {
            DEFAULT_EXPECTED_LEN
        }
    }

    /**
     * Releases the native session. The shared OrtEnvironment is NOT
     * closed here — it is a process-global singleton owned by the ORT
     * runtime. After close(), get() builds a new session.
     */
    @Synchronized
    fun close() {
        try {
            session.close()
        } finally {
            synchronized(AntiSpoof) {
                if (instance === this) instance = null
            }
        }
    }

    companion object {
        /** 64600 samples ≈ 4.04 s at 16 kHz (backend DEFAULT_EXPECTED_LEN). */
        const val DEFAULT_EXPECTED_LEN = 64600

        private const val TAG = "SedaLockAntiSpoof"

        /**
         * R2 §4 — how many AntiSpoof instances (i.e. ORT sessions) this
         * process has ever created. The singleton should keep this at 1;
         * a count above 1 is logged as a warning so session churn
         * (close() + re-get()) is visible instead of silent.
         */
        private val creations = AtomicInteger(0)

        @Volatile
        private var instance: AntiSpoof? = null

        fun get(context: Context): AntiSpoof =
            instance ?: synchronized(this) {
                instance ?: AntiSpoof(context).also {
                    instance = it
                    val n = creations.incrementAndGet()
                    if (n > 1) {
                        Log.w(
                            TAG,
                            "AntiSpoof session created $n times in this " +
                                "process — sessions should be created once " +
                                "and reused; check for close()/re-get churn",
                        )
                    }
                }
            }

        /**
         * Converts raw AASIST-L logits to a bonafide probability.
         * Accepts FloatArray (shape (2,) or (1,)) and Array<FloatArray>
         * (shape (1, 2) or (1, 1)) — the two layouts the backend handles.
         * Anything else throws IllegalStateException (fail closed).
         */
        fun logitsToBonafideProb(value: Any?): Float {
            val logits: FloatArray = when (value) {
                is FloatArray -> value
                is Array<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    val rows = value as Array<FloatArray>
                    if (rows.size != 1) {
                        throw IllegalStateException(
                            "شکل خروجی مدل ضدجعل نامعتبر است",
                        )
                    }
                    rows[0]
                }
                else -> throw IllegalStateException(
                    "شکل خروجی مدل ضدجعل نامعتبر است",
                )
            }
            return when (logits.size) {
                2 -> {
                    // [spoof, bonafide]: softmax, index 1 is bonafide.
                    val max = maxOf(logits[0], logits[1])
                    val e0 = exp((logits[0] - max).toDouble())
                    val e1 = exp((logits[1] - max).toDouble())
                    (e1 / (e0 + e1)).toFloat()
                }
                1 -> {
                    // Single bonafide logit: sigmoid.
                    (1.0 / (1.0 + exp(-logits[0].toDouble()))).toFloat()
                }
                else -> throw IllegalStateException(
                    "شکل خروجی مدل ضدجعل نامعتبر است: ${logits.size} logit",
                )
            }
        }
    }
}
