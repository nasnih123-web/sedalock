package ir.sedalock.app.ml

// SedaLock — PersianAsr (Persian speech recognition via sherpa-onnx Whisper)
// + pure Persian text helpers (word similarity).
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است؛
// به‌ویژه سازنده‌های OfflineWhisperModelConfig / OfflineModelConfig /
// FeatureConfig / OfflineRecognizerConfig و متدهای OfflineStream
// (acceptWaveform، release) و OfflineRecognizer (createStream، decode،
// getResult) باید در همان بیلد تایید شوند.
//
// آینهٔ بک‌اند: apps/backend/app/ml/persian_asr.py
//   * زبان «fa»، کار transcribe. بک‌اند faster-whisper با
//     large-v3-turbo (CTranslate2) استفاده می‌کند؛ فایل‌های آن روی
//     دستگاه قابل‌استفاده نیستند — اینجا نسخهٔ ONNX همان خانواده
//     (Whisper small int8، encoder/decoder جدا + tokens.txt) با
//     OfflineRecognizer sherpa اجرا می‌شود.
//   * توابع متنی پایین فایل (normalizePersianText، digitsToWordsInText،
//     wordSimilarity) رونوشت دقیق منطق بک‌اند‌اند: یکسان‌سازی ی/ک/ة،
//     حذف نیم‌فاصله و نقطه‌گذاری، تبدیل اعداد به حروف، و F1 اشتراک
//     Counter روی کلمات. این توابع هیچ وابستگی به android.* ندارند و
//     مستقیم در تست‌های واحد JVM تست می‌شوند (هرچند این فایل در بالا
//     android.content.Context را import می‌کند — آن import فقط برای
//     کلاس PersianAsr است و مقداردهی اولیهٔ توابع خالص به آن وابسته
//     نیست).
//
// Fail-closed: اگر فایل‌های Whisper دانلود نشده باشند، get() با
// IllegalStateException و پیام فارسی شکست می‌خورد؛ transcribe هرگز
// رشتهٔ جعلی برنمی‌گرداند.

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.util.concurrent.atomic.AtomicInteger

class PersianAsr private constructor(context: Context) : AsrEngine {

    private val recognizer: OfflineRecognizer

    init {
        val models = ModelManager.get(context)
        val encoder = models.whisperEncoderFile()
        val decoder = models.whisperDecoderFile()
        val tokens = models.whisperTokensFile()
        if (!encoder.isFile || !decoder.isFile || !tokens.isFile) {
            throw IllegalStateException(
                "مدل بازشناسی گفتار (Whisper) دانلود نشده است؛ " +
                    "نخست دانلود مدل‌ها را کامل کنید",
            )
        }
        val whisperConfig = OfflineWhisperModelConfig(
            encoder = encoder.absolutePath,
            decoder = decoder.absolutePath,
            language = "fa",
            task = "transcribe",
            tailPaddings = 1000,
        )
        val modelConfig = OfflineModelConfig(
            whisper = whisperConfig,
            tokens = tokens.absolutePath,
            numThreads = 1,
            provider = "cpu",
        )
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = AudioUtils.SAMPLE_RATE,
                featureDim = 80,
            ),
            modelConfig = modelConfig,
        )
        recognizer = OfflineRecognizer(context.assets, config)
    }

    /**
     * Transcribes 16 kHz mono float samples to Persian text (trimmed).
     * Returns "" when nothing was recognized — never a fake transcript.
     * Throws IllegalStateException (Persian message) on recognizer failure.
     */
    @Synchronized
    override fun transcribe(samples: FloatArray): String {
        require(samples.isNotEmpty()) { "نمونه‌های صوتی خالی است" }
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, AudioUtils.SAMPLE_RATE)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    /**
     * Releases the recognizer. After close(), get() builds a new one.
     *
     * NOTE: the verified sherpa-onnx 2.0.1 API surface lists release()
     * for OfflineStream (called in transcribe) but no release() for
     * OfflineRecognizer itself, so none is called here. First Gradle
     * build must confirm whether OfflineRecognizer has release()/close()
     * and, if so, call it here.
     */
    @Synchronized
    fun close() {
        synchronized(PersianAsr) {
            if (instance === this) instance = null
        }
    }

    companion object {
        private const val TAG = "SedaLockAsr"

        /**
         * R2 §4 — how many PersianAsr instances (i.e. Whisper
         * OfflineRecognizer sessions) this process has ever created.
         * The singleton should keep this at 1; a count above 1 is
         * logged as a warning so session churn (close() + re-get())
         * is visible instead of silent. transcribe() still creates one
         * OfflineStream per call — that is required by sherpa (streams
         * are single-use inference state) and is released in a finally;
         * the recognizer/session itself is created once and reused.
         */
        private val creations = AtomicInteger(0)

        @Volatile
        private var instance: PersianAsr? = null

        fun get(context: Context): PersianAsr =
            instance ?: synchronized(this) {
                instance ?: PersianAsr(context).also {
                    instance = it
                    val n = creations.incrementAndGet()
                    if (n > 1) {
                        Log.w(
                            TAG,
                            "PersianAsr session created $n times in this " +
                                "process — sessions should be created once " +
                                "and reused; check for close()/re-get churn",
                        )
                    }
                }
            }
    }
}

// ---------------------------------------------------------------------------
// Pure Persian text helpers — exact mirror of backend persian_asr.py.
// No android.* dependency: JVM-unit-testable.
// ---------------------------------------------------------------------------

private val ONES = listOf(
    "صفر", "یک", "دو", "سه", "چهار", "پنج", "شش", "هفت", "هشت", "نه",
)
private val TEENS = listOf(
    "ده", "یازده", "دوازده", "سیزده", "چهارده", "پانزده", "شانزده",
    "هفده", "هجده", "نوزده",
)
private val TENS = mapOf(
    20 to "بیست", 30 to "سی", 40 to "چهل", 50 to "پنجاه",
    60 to "شصت", 70 to "هفتاد", 80 to "هشتاد", 90 to "نود",
)
private const val PERSIAN_DIGITS = "۰۱۲۳۴۵۶۷۸۹"
private const val ARABIC_INDIC_DIGITS = "٠١٢٣٤٥٦٧٨٩"
// R1: Arabic-Indic digits ٠-٩ are converted too (backend persian_asr.py
// changed the same way). The pre-R1 regex matched only Persian ۰-۹ and
// ASCII digits.
private val DIGIT_RUN_REGEX = Regex("[۰-۹٠-٩0-9]+")

/**
 * Persian words for an integer in 0..99 (backend persian_number_words).
 * Above 99 the decimal digits are kept as-is (backend fallback).
 */
fun persianNumberWords(n: Int): String {
    if (n in 0..9) return ONES[n]
    if (n in 10..19) return TEENS[n - 10]
    if (n in TENS) return TENS.getValue(n)
    if (n in 20..99) return "${TENS.getValue((n / 10) * 10)} و ${ONES[n % 10]}"
    return n.toString()
}

/**
 * Replaces runs of Persian, Arabic-Indic or ASCII digits with Persian
 * number words (backend digits_to_words_in_text).
 */
fun digitsToWordsInText(text: String): String =
    DIGIT_RUN_REGEX.replace(text) { match ->
        val ascii = match.value.map { ch ->
            val idxFa = PERSIAN_DIGITS.indexOf(ch)
            if (idxFa >= 0) ('0' + idxFa)
            else {
                val idxAr = ARABIC_INDIC_DIGITS.indexOf(ch)
                if (idxAr >= 0) ('0' + idxAr) else ch
            }
        }.joinToString("")
        val num = ascii.toLongOrNull()
        if (num == null || num > Int.MAX_VALUE) match.value
        else persianNumberWords(num.toInt())
    }

/**
 * Normalizes Persian text for comparison (backend normalize_persian_text):
 * unifies Arabic letter variants (ي→ی، ك→ک، ة→ه), removes the zero-width
 * non-joiner and punctuation (including "_"), and collapses whitespace.
 * Note the order matches the backend: punctuation is stripped with the
 * equivalent of Python's [^\w\s] (Unicode word characters kept), and "_"
 * is removed explicitly afterwards — here both are dropped in one pass.
 */
fun normalizePersianText(text: String): String {
    val sb = StringBuilder(text.length)
    for (ch in text) {
        when (ch) {
            'ي' -> sb.append('ی')
            'ك' -> sb.append('ک')
            'ة' -> sb.append('ه')
            '\u200C' -> { /* حذف نیم‌فاصله */ }
            '_' -> { /* حذف؛ در بک‌اند هم جدا حذف می‌شود */ }
            else -> if (ch.isLetterOrDigit() || ch.isWhitespace()) sb.append(ch)
            // else: punctuation / symbol -> dropped
        }
    }
    // Collapse whitespace with Python str.split() semantics (any Unicode
    // whitespace — Kotlin's \s regex is ASCII-only, so scan by hand).
    val tokens = ArrayList<String>()
    val current = StringBuilder()
    for (ch in sb) {
        if (ch.isWhitespace()) {
            if (current.isNotEmpty()) {
                tokens.add(current.toString())
                current.clear()
            }
        } else {
            current.append(ch)
        }
    }
    if (current.isNotEmpty()) tokens.add(current.toString())
    return tokens.joinToString(" ")
}

/**
 * Counter-intersection F1 over whitespace-split normalized words
 * (backend word_similarity). Digits are converted to words BEFORE
 * normalization, exactly like the backend. Returns 0.0 when either side
 * has no tokens.
 *
 * Verified against the two real Phase-1 cases:
 *   wordSimilarity("زیتونی یوز شستو پانچ", "زیتون یوز شصت و پنج") = 2/9 ≈ 0.222
 *   wordSimilarity("شطر گل چهل و پنج", "شتر گل چهل و پنج") = 0.800
 */
fun wordSimilarity(hypothesis: String, reference: String): Float {
    val hypTokens = normalizePersianText(digitsToWordsInText(hypothesis))
        .split(" ").filter { it.isNotEmpty() }
    val refTokens = normalizePersianText(digitsToWordsInText(reference))
        .split(" ").filter { it.isNotEmpty() }
    if (hypTokens.isEmpty() || refTokens.isEmpty()) return 0f
    val counterHyp = hypTokens.groupingBy { it }.eachCount()
    val counterRef = refTokens.groupingBy { it }.eachCount()
    var overlap = 0
    for ((token, count) in counterHyp) {
        overlap += minOf(count, counterRef[token] ?: 0)
    }
    return (2f * overlap) / (hypTokens.size + refTokens.size)
}

// ---------------------------------------------------------------------------
// Combined phrase check — exact mirror of backend persian_asr.phrase_check.
// The 0.80 word-similarity gate alone is NOT a hard truth: a single F1
// number hides which words were missed and in what order, and it is
// order-blind. The phrase gate evaluates three signals together and
// passes only when ALL THREE clear their floors. Floors:
//   similarity >= 0.80, word presence >= 0.80, order (LCS) >= 0.50.
// Thresholds NOT_VALIDATED on broad data (backend persian_asr.py
// documents the two real cases: FAIL 0.222/0.20/0.20, PASS 0.800/0.80/0.80).
// ASR proves the phrase was SPOKEN, never WHO spoke it — speaker
// identity is the CAM++ cosine gate only.
// ---------------------------------------------------------------------------

/** Combined phrase-evaluation result (gate 3). */
data class PhraseCheckResult(
    val similarity: Float,
    val wordPresence: Float,
    val orderScore: Float,
    val missingWords: List<String>,
    val passed: Boolean,
)

private fun lcsLength(a: List<String>, b: List<String>): Int {
    var prev = IntArray(b.size + 1)
    for (x in a) {
        val cur = IntArray(b.size + 1)
        for (j in b.indices) {
            cur[j + 1] = if (x == b[j]) prev[j] + 1 else maxOf(prev[j + 1], cur[j])
        }
        prev = cur
    }
    return prev[b.size]
}

/**
 * Combined phrase evaluation: F1 + word presence + token order.
 * Exact mirror of backend phrase_check (same tokenization, same floors).
 */
fun phraseCheck(hypothesis: String, reference: String): PhraseCheckResult {
    val hypTokens = normalizePersianText(digitsToWordsInText(hypothesis))
        .split(" ").filter { it.isNotEmpty() }
    val refTokens = normalizePersianText(digitsToWordsInText(reference))
        .split(" ").filter { it.isNotEmpty() }
    if (hypTokens.isEmpty() || refTokens.isEmpty()) {
        return PhraseCheckResult(
            similarity = 0f,
            wordPresence = 0f,
            orderScore = 0f,
            missingWords = refTokens,
            passed = false,
        )
    }
    val similarity = wordSimilarity(hypothesis, reference)
    val counterHyp = hypTokens.groupingBy { it }.eachCount().toMutableMap()
    val counterRef = refTokens.groupingBy { it }.eachCount()
    var present = 0
    for ((token, count) in counterRef) {
        present += minOf(count, counterHyp[token] ?: 0)
    }
    val wordPresence = present.toFloat() / refTokens.size
    val missing = ArrayList<String>()
    for ((token, count) in counterRef) {
        val have = counterHyp[token] ?: 0
        repeat(maxOf(0, count - have)) { missing.add(token) }
    }
    val orderScore = lcsLength(hypTokens, refTokens).toFloat() /
        maxOf(hypTokens.size, refTokens.size)
    val passed = similarity >= VerifyPipeline.PHRASE_MIN_SIMILARITY &&
        wordPresence >= VerifyPipeline.PHRASE_MIN_PRESENCE &&
        orderScore >= VerifyPipeline.PHRASE_MIN_ORDER
    return PhraseCheckResult(
        similarity = similarity,
        wordPresence = wordPresence,
        orderScore = orderScore,
        missingWords = missing,
        passed = passed,
    )
}
