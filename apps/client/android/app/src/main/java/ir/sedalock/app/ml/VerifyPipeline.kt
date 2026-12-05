package ir.sedalock.app.ml

// SedaLock — VerifyPipeline (on-device gate orchestration).
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است.
//
// آینهٔ بک‌اند: apps/backend/app/services/lock_pipeline.py
// (run_verify_and_lock) — همان ترتیب دروازه‌ها و همان آستانه‌ها:
//   RMS >= 0.01
//     -> مدت گفتار VAD بین 1.2 تا 10.0 ثانیه
//     -> AASIST-L bonafide_prob >= 0.60
//     -> تطبیق عبارت چالشی: بررسی ترکیبی (F1 ‏>= 0.80‏ + حضور کلمه
//        ‏>= 0.80‏ + ترتیب ‏>= 0.50‏ — آینهٔ phrase_check بک‌اند، نه
//        فقط F1 تنها)
//     -> کسینوس گوینده ‏>= threshold‏ (پیش‌فرض 0.65، بازهٔ سرور 0.50–0.85)
//
// حالت‌های آفلاین (R1، Worker D):
//   ENHANCED (پیش‌فرض) = زنجیرهٔ کامل ۴ دروازه، همان بالا.
//   CONVENIENCE = بررسی سریع محلی: فقط RMS + VAD + گوینده؛ دروازه‌های
//     ضدجعل و عبارت رد می‌شوند. این حالت زنده‌بودن و عبارت را ثابت
//     نمی‌کند و فقط برای بازکردن کم‌خطر محلی با رضایت صریح کاربر است؛
//     هرگز برای قفل از راه دور یا تصمیم امنیتی استفاده نمی‌شود.
//   حالت استفاده‌شده در هر VerifyResult ثبت می‌شود (verifyMode).
//
// تفاوت عمدی با سرور: اینجا چالش (اعتبار/انقضا) و ثبت رویداد و ارسال
// فرمان قفل وجود ندارد — آن‌ها کار بک‌اند و Worker C هستند. این خط
// لوله فقط روی صدا تصمیم می‌گیرد و نتیجهٔ هر دروازه را برمی‌گرداند تا
// فراخواننده بتواند همان خطا/رویداد متناظر سرور را تولید کند.
//
// Fail-closed: هر دروازه فقط با عبور صریح رد می‌شود؛ مقدار null در
// VerifyResult یعنی «این دروازه اصلاً اجرا نشد»، نه «گذشت». centroid
// برابر null یعنی اثر صدا ثبت نشده است → REJECTED_SPEAKER با
// cosineScore برابر null (هرگز کرش نمی‌کند).
//
// تست‌پذیری: هر چهار موتور پشت یک اینترفیس کوچک‌اند؛ کلاس‌های واقعی
// (SpeakerVerifier، VadGate، AntiSpoof، PersianAsr) آن‌ها را پیاده
// می‌کنند و تست‌های واحد با موتورهای جعلی ترتیب دروازه‌ها را می‌سنجند.
//
// R2 §4 (performance, working tree only, NOT_VERIFIED — no Android SDK
// in this VM): per-gate timing via [VerifyGateTimings] + [onTiming]
// (System.nanoTime — pure JVM, so VerifyPipelineTest is unaffected;
// the pipeline itself calls NO android.util.Log). Gate order,
// thresholds and fail-closed behaviour are unchanged; the public
// verify() signature is unchanged.

import android.content.Context

/** Minimal engine interfaces so the pipeline is unit-testable with fakes. */
interface SpeakerEngine {
    fun extractEmbedding(samples: FloatArray): FloatArray
}

interface VadEngine {
    fun speechDurationSeconds(samples: FloatArray): Float
}

interface AntiSpoofEngine {
    fun bonafideProb(samples: FloatArray): Float
}

interface AsrEngine {
    fun transcribe(samples: FloatArray): String
}

enum class VerifyOutcome {
    PASS,
    TOO_QUIET,
    DURATION_INVALID,
    REJECTED_SPOOF,
    REJECTED_PHRASE,
    REJECTED_SPEAKER,
}

/**
 * Offline verification mode (R1). ENHANCED is the full 4-gate chain and
 * the default everywhere; CONVENIENCE is the local-only quick check
 * (RMS + VAD + speaker only — it proves NEITHER liveness NOR the
 * phrase, and must never drive a remote-lock decision).
 */
enum class VerifyMode {
    CONVENIENCE,
    ENHANCED,
}

/**
 * Result of one verification attempt.
 *
 * Fields are null when their gate was never reached (NOT when it passed):
 * e.g. a TOO_QUIET result has speechDurationSeconds == 0f and every
 * nullable field null, because VAD / spoof / ASR / speaker never ran.
 *
 * Full decision fields (R1): every offline decision carries
 * speechDetected / phraseMatched / speakerScore / antiSpoofScore /
 * audioQuality / modelHealth / voiceprintAvailable / guardActive /
 * deviceLockReady. speakerScore mirrors cosineScore and antiSpoofScore
 * mirrors bonafideProb (kept under both names so the audit record and
 * the gate code read the same value). guardActive / deviceLockReady
 * are null here: VerifyPipeline cannot know them — the caller
 * (GuardService) fills them in when it copies the result into its
 * audit record. modelHealth is "ok" whenever this pipeline was
 * constructed (construction itself fails closed when a model is
 * missing, so a result only exists with healthy models).
 */
data class VerifyResult(
    val outcome: VerifyOutcome,
    val rms: Float,
    val speechDurationSeconds: Float,
    val bonafideProb: Float?,
    val transcript: String?,
    val phraseSimilarity: Float?,
    val cosineScore: Float?,
    val speechDetected: Boolean = false,
    val phraseMatched: Boolean? = null,
    val speakerScore: Float? = null,
    val antiSpoofScore: Float? = null,
    val audioQuality: Float = 0f,
    val modelHealth: String? = null,
    val voiceprintAvailable: Boolean = false,
    val guardActive: Boolean? = null,
    val deviceLockReady: Boolean? = null,
    val verifyMode: VerifyMode = VerifyMode.ENHANCED,
)

/**
 * R2 §4 — per-gate timing for one verify() call, in milliseconds.
 * -1 means "that gate never ran" (an earlier gate rejected first).
 * Filled by [VerifyPipeline.verify] and delivered to [VerifyPipeline.onTiming];
 * the pipeline itself never logs (it must stay unit-testable on the JVM).
 */
data class VerifyGateTimings(
    var rmsMs: Long = -1,
    var vadMs: Long = -1,
    var spoofMs: Long = -1,
    var asrMs: Long = -1,
    var speakerMs: Long = -1,
    var totalMs: Long = -1,
)

class VerifyPipeline(
    private val speaker: SpeakerEngine,
    private val vad: VadEngine,
    private val antiSpoof: AntiSpoofEngine,
    private val asr: AsrEngine,
    /** The exact challenge phrase the user was asked to read. */
    private val expectedPhrase: String,
) {

    /**
     * R2 §4 — optional timing sink, invoked once per verify() with the
     * result and its per-gate timings. Null by default (unit tests and
     * any caller that does not care pay nothing but the nanoTime
     * reads). GuardService sets it to log one summary line per verify.
     */
    var onTiming: ((VerifyResult, VerifyGateTimings) -> Unit)? = null

    /**
     * Runs the gates in server order over 16 kHz mono float samples.
     *
     * @param samples recorded audio (16 kHz mono, [-1, 1]).
     * @param centroid enrolled voiceprint centroid (192-dim L2-normalized),
     *   or null when no voiceprint is enrolled -> REJECTED_SPEAKER.
     * @param threshold speaker cosine threshold from the server
     *   (default 0.65, server range 0.50–0.85).
     * @param mode ENHANCED (default, full 4-gate chain) or CONVENIENCE
     *   (RMS + VAD + speaker only; skips anti-spoof and phrase — see
     *   [VerifyMode]). The mode used is recorded in the result.
     *
     * ANTI_SPOOF_UNAVAILABLE: there is deliberately NO VerifyOutcome for
     * it. When the anti-spoof model is missing/unavailable,
     * AntiSpoof.get()/bonafideProb() throws IllegalStateException and
     * this function throws too — the caller (GuardService.verifySegment)
     * catches it, drops the segment and never locks (fail closed). Adding
     * an outcome value would break GuardService's exhaustive `when`, so
     * the exception path IS the native ANTI_SPOOF_UNAVAILABLE signal.
     */
    fun verify(
        samples: FloatArray,
        centroid: FloatArray?,
        threshold: Float,
        mode: VerifyMode = VerifyMode.ENHANCED,
    ): VerifyResult {
        // R2 §4 — timing wrapper. The gate code below is untouched;
        // only the wall-clock around it is measured (nanoTime is pure
        // JVM, so the unit tests keep passing without Android stubs).
        // -1 in a field means that gate never ran for this segment.
        val timings = VerifyGateTimings()
        val startNs = System.nanoTime()
        val result = verifyInternal(samples, centroid, threshold, mode, timings)
        timings.totalMs = (System.nanoTime() - startNs) / 1_000_000
        onTiming?.invoke(result, timings)
        return result
    }

    /**
     * The gates, in server order — identical logic to the old verify()
     * body; the only additions are the timing assignments around each
     * engine call. Gate order, thresholds and every early return are
     * unchanged (see VerifyPipelineTest, which covers each one).
     */
    private fun verifyInternal(
        samples: FloatArray,
        centroid: FloatArray?,
        threshold: Float,
        mode: VerifyMode,
        timings: VerifyGateTimings,
    ): VerifyResult {
        // Gate 1a: signal quality — RMS (server: AUDIO_TOO_QUIET).
        val rmsStartNs = System.nanoTime()
        val rms = AudioUtils.rmsEnergy(samples)
        timings.rmsMs = (System.nanoTime() - rmsStartNs) / 1_000_000
        if (rms < RMS_MIN) {
            return VerifyResult(
                outcome = VerifyOutcome.TOO_QUIET,
                rms = rms,
                speechDurationSeconds = 0f,
                bonafideProb = null,
                transcript = null,
                phraseSimilarity = null,
                cosineScore = null,
                speechDetected = false,
                phraseMatched = null,
                speakerScore = null,
                antiSpoofScore = null,
                audioQuality = rms,
                modelHealth = "ok",
                voiceprintAvailable = centroid != null,
                verifyMode = mode,
            )
        }

        // Gate 1b: signal quality — VAD speech duration (server:
        // AUDIO_DURATION_INVALID).
        val vadStartNs = System.nanoTime()
        val duration = vad.speechDurationSeconds(samples)
        timings.vadMs = (System.nanoTime() - vadStartNs) / 1_000_000
        if (duration < MIN_SPEECH_SECONDS || duration > MAX_SPEECH_SECONDS) {
            return VerifyResult(
                outcome = VerifyOutcome.DURATION_INVALID,
                rms = rms,
                speechDurationSeconds = duration,
                bonafideProb = null,
                transcript = null,
                phraseSimilarity = null,
                cosineScore = null,
                speechDetected = duration > 0f,
                phraseMatched = null,
                speakerScore = null,
                antiSpoofScore = null,
                audioQuality = rms,
                modelHealth = "ok",
                voiceprintAvailable = centroid != null,
                verifyMode = mode,
            )
        }

        // CONVENIENCE mode: skip gates 2 (anti-spoof) and 3 (phrase)
        // entirely and go straight to the speaker check. The skipped
        // gates stay null in the result — null means "never ran", never
        // "passed". See [VerifyMode] for the security scope of this mode.
        if (mode == VerifyMode.CONVENIENCE) {
            return verifySpeakerOnly(samples, centroid, threshold, rms, duration, timings)
        }

        // Gate 2: anti-spoof (server: REJECTED_SPOOF). Any engine failure
        // throws here instead of producing a score — fail closed.
        val spoofStartNs = System.nanoTime()
        val prob = antiSpoof.bonafideProb(samples)
        timings.spoofMs = (System.nanoTime() - spoofStartNs) / 1_000_000
        if (prob < SPOOF_MIN_PROB) {
            return VerifyResult(
                outcome = VerifyOutcome.REJECTED_SPOOF,
                rms = rms,
                speechDurationSeconds = duration,
                bonafideProb = prob,
                transcript = null,
                phraseSimilarity = null,
                cosineScore = null,
                speechDetected = true,
                phraseMatched = null,
                speakerScore = null,
                antiSpoofScore = prob,
                audioQuality = rms,
                modelHealth = "ok",
                voiceprintAvailable = centroid != null,
                verifyMode = mode,
            )
        }

        // Gate 3: challenge-phrase match (server: REJECTED_PHRASE).
        // R1 combined check (mirror of backend phrase_check): F1
        // similarity + word presence + token order must ALL clear their
        // floors. A bare similarity number is not a hard truth.
        // ASR proves the phrase was SPOKEN, never WHO spoke it — speaker
        // identity is gate 4 only.
        val asrStartNs = System.nanoTime()
        val transcript = asr.transcribe(samples)
        timings.asrMs = (System.nanoTime() - asrStartNs) / 1_000_000
        val check = phraseCheck(transcript, expectedPhrase)
        if (!check.passed) {
            return VerifyResult(
                outcome = VerifyOutcome.REJECTED_PHRASE,
                rms = rms,
                speechDurationSeconds = duration,
                bonafideProb = prob,
                transcript = transcript,
                phraseSimilarity = check.similarity,
                cosineScore = null,
                speechDetected = true,
                phraseMatched = false,
                speakerScore = null,
                antiSpoofScore = prob,
                audioQuality = rms,
                modelHealth = "ok",
                voiceprintAvailable = centroid != null,
                verifyMode = mode,
            )
        }

        // Gate 4: speaker match (server: REJECTED_SPEAKER).
        return verifySpeaker(
            samples, centroid, threshold, rms, duration,
            bonafideProb = prob, transcript = transcript,
            phraseSimilarity = check.similarity, phraseMatched = true,
            mode = mode, timings = timings,
        )
    }

    /**
     * Speaker-only tail shared by both modes: null centroid or a cosine
     * below threshold rejects; otherwise PASS. The [phraseMatched] /
     * [bonafideProb] arguments are null in CONVENIENCE mode (those gates
     * never ran) and filled in ENHANCED mode.
     */
    private fun verifySpeaker(
        samples: FloatArray,
        centroid: FloatArray?,
        threshold: Float,
        rms: Float,
        duration: Float,
        bonafideProb: Float?,
        transcript: String?,
        phraseSimilarity: Float?,
        phraseMatched: Boolean?,
        mode: VerifyMode,
        timings: VerifyGateTimings,
    ): VerifyResult {
        if (centroid == null) {
            return VerifyResult(
                outcome = VerifyOutcome.REJECTED_SPEAKER,
                rms = rms,
                speechDurationSeconds = duration,
                bonafideProb = bonafideProb,
                transcript = transcript,
                phraseSimilarity = phraseSimilarity,
                cosineScore = null,
                speechDetected = true,
                phraseMatched = phraseMatched,
                speakerScore = null,
                antiSpoofScore = bonafideProb,
                audioQuality = rms,
                modelHealth = "ok",
                voiceprintAvailable = false,
                verifyMode = mode,
            )
        }
        val speakerStartNs = System.nanoTime()
        val embedding = speaker.extractEmbedding(samples)
        timings.speakerMs = (System.nanoTime() - speakerStartNs) / 1_000_000
        val cosine = AudioUtils.cosineSimilarity(embedding, centroid)
        if (cosine < threshold) {
            return VerifyResult(
                outcome = VerifyOutcome.REJECTED_SPEAKER,
                rms = rms,
                speechDurationSeconds = duration,
                bonafideProb = bonafideProb,
                transcript = transcript,
                phraseSimilarity = phraseSimilarity,
                cosineScore = cosine,
                speechDetected = true,
                phraseMatched = phraseMatched,
                speakerScore = cosine,
                antiSpoofScore = bonafideProb,
                audioQuality = rms,
                modelHealth = "ok",
                voiceprintAvailable = true,
                verifyMode = mode,
            )
        }
        return VerifyResult(
            outcome = VerifyOutcome.PASS,
            rms = rms,
            speechDurationSeconds = duration,
            bonafideProb = bonafideProb,
            transcript = transcript,
            phraseSimilarity = phraseSimilarity,
            cosineScore = cosine,
            speechDetected = true,
            phraseMatched = phraseMatched,
            speakerScore = cosine,
            antiSpoofScore = bonafideProb,
            audioQuality = rms,
            modelHealth = "ok",
            voiceprintAvailable = true,
            verifyMode = mode,
        )
    }

    /** CONVENIENCE-mode tail: RMS + VAD already passed; speaker only. */
    private fun verifySpeakerOnly(
        samples: FloatArray,
        centroid: FloatArray?,
        threshold: Float,
        rms: Float,
        duration: Float,
        timings: VerifyGateTimings,
    ): VerifyResult = verifySpeaker(
        samples, centroid, threshold, rms, duration,
        bonafideProb = null, transcript = null,
        phraseSimilarity = null, phraseMatched = null,
        mode = VerifyMode.CONVENIENCE, timings = timings,
    )

    companion object {
        /** Server gate: RMS >= 0.01 (lock_pipeline.py). */
        const val RMS_MIN = 0.01f

        /** Server gate: VAD speech duration in [1.2, 10.0] seconds. */
        const val MIN_SPEECH_SECONDS = 1.2f
        const val MAX_SPEECH_SECONDS = 10.0f

        /** Server gate: AASIST-L bonafide_prob >= 0.60 (config.py). */
        const val SPOOF_MIN_PROB = 0.60f

        /** Server gate: ASR word similarity >= 0.80. */
        const val PHRASE_MIN_SIMILARITY = 0.80f

        /**
         * R1 combined phrase floors (mirror of backend phrase_check):
         * word presence >= 0.80 and token-order (LCS) score >= 0.50.
         * All three floors must clear for the phrase gate to pass; see
         * [phraseCheck] in PersianAsr.kt. Thresholds NOT_VALIDATED on
         * broad data (backend persian_asr.py documents the two real
         * cases they discriminate).
         */
        const val PHRASE_MIN_PRESENCE = 0.80f
        const val PHRASE_MIN_ORDER = 0.50f

        /** Server default speaker threshold (Device.similarity_threshold). */
        const val DEFAULT_SPEAKER_THRESHOLD = 0.65f

        /**
         * Backend enroll-audio coherence floor (voiceprint_enroll.py):
         * the minimum pairwise cosine between enrollment embeddings.
         */
        const val MIN_PAIRWISE_COSINE = 0.55f

        /**
         * Enrollment coherence check (R1): the minimum pairwise cosine
         * across the sample embeddings. Throws IllegalStateException
         * (Persian message) when it is below [MIN_PAIRWISE_COSINE].
         *
         * WIRING GAP — read before relying on this: nothing calls this
         * yet. VoiceLockPlugin.finalizeVoiceprint (not this file) embeds
         * and centroids without a coherence check, so native enrollment
         * can finalize incoherent samples that the backend enroll-audio
         * endpoint would reject at 0.55. The plugin owner must call
         * checkEnrollmentCoherence(embeddings) before computeCentroid().
         * Until then, native enrollment coherence is UNENFORCED.
         */
        fun checkEnrollmentCoherence(
            embeddings: List<FloatArray>,
            minPairwise: Float = MIN_PAIRWISE_COSINE,
        ): Float {
            require(embeddings.size >= 2) {
                "برای بررسی سازگاری حداقل ۲ نمونه لازم است"
            }
            var worst = 1f
            for (i in embeddings.indices) {
                for (j in i + 1 until embeddings.size) {
                    val c = AudioUtils.cosineSimilarity(embeddings[i], embeddings[j])
                    if (c < worst) worst = c
                }
            }
            if (worst < minPairwise) {
                throw IllegalStateException(
                    "نمونه‌های صدا با هم سازگار نیستند",
                )
            }
            return worst
        }

        /**
         * Builds a pipeline wired to the real on-device engines.
         * A fresh pipeline is built per challenge attempt because the
         * expected phrase is per-attempt state.
         */
        fun create(context: Context, expectedPhrase: String): VerifyPipeline =
            VerifyPipeline(
                speaker = SpeakerVerifier.get(context),
                vad = VadGate.get(context),
                antiSpoof = AntiSpoof.get(context),
                asr = PersianAsr.get(context),
                expectedPhrase = expectedPhrase,
            )

        /**
         * Centroid = L2-normalized mean of the sample embeddings.
         * Mirrors backend voiceprint_enroll.py (mean -> divide by norm).
         * Throws IllegalArgumentException on an empty list and
         * IllegalStateException when the mean has zero norm.
         * The result has L2 norm 1.0, inside the sync API's accepted
         * 0.99–1.01 window.
         */
        fun computeCentroid(embeddings: List<FloatArray>): FloatArray {
            require(embeddings.isNotEmpty()) {
                "برای ساخت اثر صدا حداقل یک نمونه لازم است"
            }
            val dim = embeddings.first().size
            require(embeddings.all { it.size == dim }) {
                "بردارهای صدا هم‌بعد نیستند"
            }
            val mean = FloatArray(dim)
            for (emb in embeddings) {
                for (i in 0 until dim) mean[i] += emb[i]
            }
            for (i in 0 until dim) mean[i] /= embeddings.size
            val centroid = AudioUtils.l2Normalize(mean)
            if (centroid.all { it == 0f }) {
                throw IllegalStateException("میانگین بردارهای صدا خالی است")
            }
            return centroid
        }

        /**
         * Intra-speaker spread: the POPULATION standard deviation of
         * (1 - cosine(embedding_i, centroid)) across the samples.
         * 0.0 means all samples are identical to the centroid direction;
         * larger values mean the enrollment samples disagree more.
         * (Definition chosen here — the backend does not compute this
         * value; it is an enrollment-quality signal for the UI only and
         * never gates verification.)
         */
        fun intraSpeakerStd(
            embeddings: List<FloatArray>,
            centroid: FloatArray,
        ): Float {
            require(embeddings.isNotEmpty()) {
                "برای محاسبهٔ پراکندگی حداقل یک نمونه لازم است"
            }
            val distances = embeddings.map { emb ->
                1f - AudioUtils.cosineSimilarity(emb, centroid)
            }
            val mean = distances.sum() / distances.size
            var variance = 0.0
            for (d in distances) {
                val diff = d - mean
                variance += diff * diff
            }
            variance /= distances.size
            return kotlin.math.sqrt(variance).toFloat()
        }
    }
}
