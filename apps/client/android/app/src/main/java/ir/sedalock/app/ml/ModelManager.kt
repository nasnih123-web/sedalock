package ir.sedalock.app.ml

// SedaLock — ModelManager (on-device ML model downloader + verifier).
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است؛
// پیش از آن هیچ ادعایی دربارهٔ درست‌بودن کامپایل آن نمی‌شود.
//
// چه می‌کند:
//   مدل‌های لازم برای موتور ML روی‌دستگاه را در نخستین اجرا دانلود می‌کند
//   و با SHA-256 راستی‌آزمایی می‌کند. فایل‌ها در
//       <filesDir>/models/
//   قرار می‌گیرند و هرگز داخل APK باندل نمی‌شوند (به‌ویژه Whisper small که
//   حدود ۳۷۵ مگابایت است).
//
// مدل‌ها (URL و هش‌ها از اسکریپت بک‌اند infra/scripts/fetch_models.sh و
// کارت‌های منتشرشدهٔ Hugging Face برداشته شده‌اند):
//   1) CAM++          ‏28,281,164‏ B — هش منتشرشده (سه منبع مستقل)
//   2) silero_vad v5  ‏2,313,101‏ B — هش فایل v5 (نه v4!)
//   3) AASIST-L       ‏766,114‏ B — هش منتشرشده‌ای ندارد؛ هش زیر همان
//      هشی است که در MANIFEST.sha256 بک‌اند ثبت شده و فقط برای مقایسهٔ
//      آینده است
//   4) Whisper small int8 (sherpa-ONNX) از ریپوی
//      csukuangfj/sherpa-onnx-whisper-small:
//        small-encoder.int8.onnx  112,442,483 B
//        small-decoder.int8.onnx  262,226,114 B
//        small-tokens.txt         816,730 B
//      مجموع Whisper ≈ 375,485,327 B ≈ 375 مگابایت.
//      هش‌های encoder/decoder از خود فایل‌های دانلودشده از همین
//      ریپو محاسبه شده‌اند (راستی‌آزمایی مستقیم، 2026-12-05)؛
//      کارت این ریپو جدول SHA-256 منتشرشده ندارد (برخلاف ریپوی
//      CHOCHICHO برای turbo). اندازه‌ها با فهرست فایل‌های ریپو
//      مطابقت دارند. tokens.txt همان توکنایزر چندزبانه است و با
//      tokens.txt ریپوی turbo بایت‌به‌بایت یکی است، پس هش آن هم
//      همان است. برای اینکه جفت URL+هش تغییرناپذیر بماند، URLها به
//      کامیت 8f3c18b358db4d1f2fc1eae49d75cd20989e4309 پین شده‌اند.
//      اگر مالک ریپوی دیگری را ترجیح دهد، فقط ثابت‌های
//      WHISPER_REPO / WHISPER_REPO_COMMIT / WHISPER_*_SHA256 همین
//      فایل عوض می‌شوند.
//
// تصمیم (issue 6b، 2026-12-05): جایگزینی large-v3-turbo int8
// (~1,039 مگابایت) با small int8 (~375 مگابایت) — مجموع دانلود
// از 1,070,047,493 به 406,845,706 بایت (62٪ کمتر). دلیل: کار ASR
// روی دستگاه فقط بررسی عبارت ثابت قفل است (phraseCheck در
// PersianAsr.kt)، نه رونویسی آزاد؛ هویت گوینده فقط با CAM++
// سنجیده می‌شود. با این حال دقت فارسی small روی FLEURS (مقالهٔ
// Whisper، جدول 13) WER ‏55.8٪ است در برابر ~18.7٪ برای
// large-v3-turbo — پس عبارت‌های سفارشی طولانی‌تر ممکن است بیشتر
// رد شوند. راستی‌آزمایی روی دستگاه (Gate-4) با صدای واقعی مالک
// پیش از اعتماد به آن لازم است؛ اگر دروازهٔ عبارت بیش از حد رد
// کرد، برگشت به turbo فقط با عوض‌کردن ثابت‌های WHISPER_* همین
// فایل انجام می‌شود. بک‌اند همچنان faster-whisper large-v3-turbo
// دارد (سرور، محدودیت حجم ندارد) و عوض نشده است.
//
// رفتار fail-closed:
//   * ensureModelsLoaded فقط وقتی true برمی‌گرداند که هر ۶ فایل موجود و
//     هش‌دار باشند. دانلود ناقص، هش نامطابق، یا خطای شبکه → false.
//   * فایل‌ها اتمی نوشته می‌شوند: دانلود در ‎.tmp‎ و پس از تایید هش،
//     rename به نام نهایی. فایل ‎.tmp‎ ناقص هرگز «مدل» شمرده نمی‌شود.
//   * isReady فقط وجود + اندازهٔ دقیق فایل‌ها را چک می‌کند (ارزان، برای
//     هر بار فراخوانی). راستی‌آزمایی کامل SHA-256 فقط در
//     ensureModelsLoaded انجام می‌شود؛ پیش از استفادهٔ واقعی از مدل‌ها
//     باید همان فراخوانی شده باشد.
//
// نکتهٔ شبکه: دانلود با HttpURLConnection انجام می‌شود و ریدایرکت‌های
// huggingface.co / github.com دنبال می‌شوند. دانلود باید در نخ پس‌زمینه
// (نه نخ UI) صدا زده شود؛ این کلاس خودش نخ نمی‌سازد.

import android.content.Context
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class ModelManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext

    /** Root directory for all downloaded models: <filesDir>/models */
    fun modelDir(): File = File(appContext.filesDir, MODELS_DIR_NAME)

    fun campplusFile(): File = File(modelDir(), CAMPPLUS_FILE_NAME)
    fun vadFile(): File = File(modelDir(), VAD_FILE_NAME)
    fun antiSpoofFile(): File = File(modelDir(), ANTI_SPOOF_FILE_NAME)
    fun whisperDir(): File = File(modelDir(), WHISPER_DIR_NAME)
    fun whisperEncoderFile(): File = File(whisperDir(), WHISPER_ENCODER_FILE_NAME)
    fun whisperDecoderFile(): File = File(whisperDir(), WHISPER_DECODER_FILE_NAME)
    fun whisperTokensFile(): File = File(whisperDir(), WHISPER_TOKENS_FILE_NAME)

    /**
     * Cheap readiness check: every expected file exists with exactly the
     * expected byte size. This catches missing / truncated files but it is
     * NOT a hash check — full SHA-256 verification happens in
     * [ensureModelsLoaded]. Never report ready when a file is missing.
     */
    fun isReady(): Boolean = ALL_SPECS.all { spec ->
        val f = File(modelDir(), spec.relativePath)
        f.isFile && f.length() == spec.sizeBytes
    }

    /**
     * Per-file download state, cheap to compute (size only — no hashing).
     * `downloadedBytes` counts the finished file when its size matches,
     * else the bytes of a partial `.tmp` resume file, else 0. READY here
     * means "present with the exact expected size"; the full SHA-256
     * check still only happens in [ensureModelsLoaded].
     */
    data class ModelStatus(
        val key: String,
        val sizeBytes: Long,
        val downloadedBytes: Long,
        val state: ModelFileState,
        val sourceUrl: String,
    )

    enum class ModelFileState { READY, PARTIAL, MISSING }

    fun modelStatuses(): List<ModelStatus> = ALL_SPECS.map { spec ->
        val target = File(modelDir(), spec.relativePath)
        val tmp = File(target.parentFile, target.name + TMP_SUFFIX)
        when {
            target.isFile && target.length() == spec.sizeBytes ->
                ModelStatus(spec.key, spec.sizeBytes, spec.sizeBytes, ModelFileState.READY, spec.url)
            tmp.isFile && tmp.length() > 0 ->
                ModelStatus(spec.key, spec.sizeBytes, minOf(tmp.length(), spec.sizeBytes), ModelFileState.PARTIAL, spec.url)
            else ->
                ModelStatus(spec.key, spec.sizeBytes, 0L, ModelFileState.MISSING, spec.url)
        }
    }

    /**
     * Bytes still held by the superseded Whisper directory
     * (`whisper-large-v3-turbo-int8`), 0 when it is absent. Shown by
     * the download screen so the user sees the old ~1 GB being freed
     * once the new models are complete.
     */
    fun legacyWhisperBytes(): Long {
        val legacy = File(modelDir(), LEGACY_WHISPER_DIR_NAME)
        if (!legacy.isDirectory) return 0L
        return legacy.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** Per-file progress report for the download screen. */
    data class ModelProgress(
        val key: String,
        val fileDownloadedBytes: Long,
        val fileTotalBytes: Long,
        val overallFraction: Float,
    )

    /**
     * Downloads every missing or corrupt model and verifies all of them
     * with SHA-256. Returns true only if ALL models are present and
     * hash-verified afterwards. Returns false (never throws) on any
     * download / verification failure so the caller can show a Persian
     * retry message. Must be called off the main thread.
     *
     * R2 §4 — the off-main-thread rule is now ENFORCED, not just
     * documented: a call on the main thread logs an error and returns
     * false immediately (fail closed — never block the UI on a ~407 MB
     * download + SHA-256 pass). All current callers already run on the
     * plugin background executor (VoiceLockPlugin), so no caller
     * changes behaviour.
     *
     * @param onProgress invoked per file with (key, bytes downloaded
     *   for that file, that file's total bytes, overall fraction 0f..1f);
     *   key is an English file key (e.g. "campplus"); the caller maps
     *   it to a Persian label for display. On success the superseded
     *   Whisper directory (if any) is deleted to free the old ~1 GB.
     */
    fun ensureModelsLoaded(onProgress: (ModelProgress) -> Unit): Boolean {
        if (Looper.getMainLooper().isCurrentThread) {
            Log.e(
                TAG,
                "ensureModelsLoaded called on the main thread — refusing " +
                    "to block the UI on model download + SHA-256",
            )
            return false
        }
        return try {
            val dir = modelDir()
            if (!dir.exists() && !dir.mkdirs()) {
                Log.e(TAG, "could not create models dir: $dir")
                return false
            }
            val totalBytes = ALL_SPECS.sumOf { it.sizeBytes }
            var doneBytes = 0L
            for (spec in ALL_SPECS) {
                val target = File(dir, spec.relativePath)
                target.parentFile?.mkdirs()
                if (!isFileValid(target, spec)) {
                    onProgress(ModelProgress(spec.key, 0L, spec.sizeBytes, doneBytes.toFloat() / totalBytes))
                    download(spec, target) { downloadedThisFile ->
                        val overall =
                            (doneBytes + downloadedThisFile).toFloat() / totalBytes
                        onProgress(
                            ModelProgress(
                                spec.key,
                                downloadedThisFile,
                                spec.sizeBytes,
                                overall.coerceIn(0f, 1f),
                            ),
                        )
                    }
                    if (!isFileValid(target, spec)) {
                        Log.e(TAG, "verification failed after download: ${spec.relativePath}")
                        return false
                    }
                }
                doneBytes += spec.sizeBytes
                onProgress(ModelProgress(spec.key, spec.sizeBytes, spec.sizeBytes, doneBytes.toFloat() / totalBytes))
            }
            deleteLegacyWhisperDir()
            true
        } catch (e: Exception) {
            Log.e(TAG, "ensureModelsLoaded failed", e)
            false
        }
    }

    /**
     * Same as [ensureModelsLoaded] with a compact (stageName,
     * overallFraction) callback; kept for existing callers.
     */
    fun ensureModelsLoaded(onProgress: (String, Float) -> Unit): Boolean =
        ensureModelsLoaded { progress -> onProgress(progress.key, progress.overallFraction) }

    /**
     * Deletes the superseded Whisper directory after a successful
     * download. Only that exact legacy directory name is ever removed.
     */
    private fun deleteLegacyWhisperDir() {
        val legacy = File(modelDir(), LEGACY_WHISPER_DIR_NAME)
        if (!legacy.isDirectory) return
        if (legacy.deleteRecursively()) {
            Log.i(TAG, "removed legacy whisper dir: $LEGACY_WHISPER_DIR_NAME")
        } else {
            Log.w(TAG, "could not remove legacy whisper dir: $LEGACY_WHISPER_DIR_NAME")
        }
    }

    private fun isFileValid(file: File, spec: ModelSpec): Boolean {
        if (!file.isFile || file.length() != spec.sizeBytes) return false
        return try {
            sha256Hex(file).equals(spec.sha256, ignoreCase = true)
        } catch (e: Exception) {
            Log.e(TAG, "hash failed for ${spec.relativePath}", e)
            false
        }
    }

    /**
     * Downloads [spec.url] to [target] atomically (via a .tmp file, renamed
     * only after the SHA-256 check passes). Resumes a previous partial
     * .tmp download with an HTTP Range request when the server honours it.
     */
    private fun download(
        spec: ModelSpec,
        target: File,
        onBytes: (Long) -> Unit,
    ) {
        val tmp = File(target.parentFile, target.name + TMP_SUFFIX)
        var downloaded: Long = if (tmp.isFile) tmp.length() else 0L
        if (downloaded >= spec.sizeBytes) {
            // A stale .tmp at least as large as the target cannot be a
            // resume base; restart from scratch.
            tmp.delete()
            downloaded = 0L
        }
        val connection = (URL(spec.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            if (downloaded > 0) setRequestProperty("Range", "bytes=$downloaded-")
        }
        try {
            connection.connect()
            val code = connection.responseCode
            val resumed = code == HttpURLConnection.HTTP_PARTIAL
            if (code != HttpURLConnection.HTTP_OK && !resumed) {
                throw IOException(
                    "دانلود مدل ناموفق شد (${spec.key}): HTTP $code",
                )
            }
            if (!resumed && downloaded > 0) {
                // Server ignored Range: restart cleanly.
                tmp.delete()
                downloaded = 0L
            }
            val input = connection.inputStream
            FileOutputStream(tmp, resumed).use { out ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    downloaded += read
                    onBytes(downloaded)
                    if (downloaded > spec.sizeBytes) {
                        throw IOException(
                            "دانلود مدل بزرگ‌تر از حد انتظار شد (${spec.key})",
                        )
                    }
                }
                out.flush()
            }
            if (tmp.length() != spec.sizeBytes) {
                throw IOException(
                    "دانلود مدل ناقص ماند (${spec.key}): " +
                        "${tmp.length()} از ${spec.sizeBytes} بایت",
                )
            }
            if (!sha256Hex(tmp).equals(spec.sha256, ignoreCase = true)) {
                tmp.delete()
                throw IOException(
                    "هش SHA-256 مدل مطابقت ندارد (${spec.key})؛ " +
                        "فایل دانلودشده حذف شد",
                )
            }
            if (!tmp.renameTo(target)) {
                // renameTo can fail across filesystems; fall back to copy.
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val TAG = "ModelManager"
        private const val MODELS_DIR_NAME = "models"
        private const val WHISPER_DIR_NAME = "whisper-small-int8"
        private const val LEGACY_WHISPER_DIR_NAME = "whisper-large-v3-turbo-int8"
        private const val TMP_SUFFIX = ".tmp"
        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val BUFFER_SIZE = 64 * 1024

        /** Voiceprint model version string sent to the server on sync. */
        const val MODEL_VERSION = "3dspeaker_campplus_zh_en_16k_v1"

        /**
         * Issue 6b (2026-12-05): total on-device download for the
         * full model set (sum of ALL_SPECS): 406,845,706 bytes
         * ≈ 407 MB (≈ 388 MiB). Before (Whisper large-v3-turbo
         * int8): 1,070,047,493 bytes ≈ 1.07 GB — a 663,201,787-byte
         * (62%) reduction. Whisper small int8 alone is 375,485,327
         * bytes. This is DOWNLOAD size on first enrollment;
         * runtime RAM is separate and was NOT measured on a device
         * here — no runtime measurement is possible in this VM, and
         * the RAM cost of holding the Whisper encoder+decoder plus
         * CAM++/VAD/AASIST sessions at once is unmeasured until an
         * on-device run. Keep the download on Wi‑Fi / unmetered
         * connections where the caller can choose; the guard never
         * pulls models silently (GuardService stops itself when
         * models are not ready).
         */
        const val TOTAL_DOWNLOAD_BYTES = 406_845_706L

        const val CAMPPLUS_FILE_NAME = "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
        const val VAD_FILE_NAME = "silero_vad.onnx"
        const val ANTI_SPOOF_FILE_NAME = "aasist_l.onnx"
        const val WHISPER_ENCODER_FILE_NAME = "encoder.int8.onnx"
        const val WHISPER_DECODER_FILE_NAME = "decoder.int8.onnx"
        const val WHISPER_TOKENS_FILE_NAME = "tokens.txt"

        /**
         * Sherpa-compatible Whisper export used on-device. The repo is
         * pinned to one commit (WHISPER_REPO_COMMIT) so the URL + hash
         * pair below is immutable: if the repo files ever change, the
         * pinned URLs still serve the verified bytes. The encoder /
         * decoder SHA-256 values were computed by downloading the exact
         * files from these URLs on 2026-12-05 (this repo's README
         * publishes no hash table, unlike CHOCHICHO's turbo repo);
         * the sizes match the repo file listing. tokens.txt is the
         * shared multilingual tokenizer — byte-identical to the turbo
         * repo's tokens.txt, hence the same hash. Downloads fail
         * closed on any mismatch, so a stale hash can never silently
         * load a different model. Changing the repo means updating
         * the three SHA-256 constants below to the hashes published
         * by — or computed from — the new repo.
         */
        const val WHISPER_REPO = "csukuangfj/sherpa-onnx-whisper-small"
        const val WHISPER_REPO_COMMIT = "8f3c18b358db4d1f2fc1eae49d75cd20989e4309"
        const val WHISPER_ENCODER_SHA256 =
            "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9"
        const val WHISPER_DECODER_SHA256 =
            "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee"
        const val WHISPER_TOKENS_SHA256 =
            "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"

        @Volatile
        private var instance: ModelManager? = null

        /**
         * R2 §4 — how many ModelManager instances this process has ever
         * created. The singleton (double-checked locking, @Volatile)
         * was already correct; the counter only makes a second
         * construction visible. Expected value: 1.
         */
        private val creations = AtomicInteger(0)

        fun get(context: Context): ModelManager =
            instance ?: synchronized(this) {
                instance ?: ModelManager(context).also {
                    instance = it
                    val n = creations.incrementAndGet()
                    if (n > 1) {
                        Log.w(
                            TAG,
                            "ModelManager created $n times in this process " +
                                "— it should be a single shared instance",
                        )
                    }
                }
            }

        // Full spec table (private). The public constants above stay
        // together so a repo/hash change is a one-place edit.
        private val ALL_SPECS: List<ModelSpec> = listOf(
            ModelSpec(
                key = "campplus",
                relativePath = CAMPPLUS_FILE_NAME,
                url = "https://huggingface.co/kouhxp/sherpa-onnx-diarization-models" +
                    "/resolve/main/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx",
                sizeBytes = 28_281_164L,
                sha256 = "aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2",
            ),
            ModelSpec(
                key = "silero_vad",
                relativePath = VAD_FILE_NAME,
                // NOTE: the v5 asset (128-dim state), NOT the plain
                // silero_vad.onnx asset (v4, 64-dim state).
                url = "https://github.com/k2-fsa/sherpa-onnx/releases" +
                    "/download/asr-models/silero_vad_v5.onnx",
                sizeBytes = 2_313_101L,
                sha256 = "6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396",
            ),
            ModelSpec(
                key = "aasist_l",
                relativePath = ANTI_SPOOF_FILE_NAME,
                url = "https://huggingface.co/SpeechAntiSpoofingBenchmarks/AASIST-L" +
                    "/resolve/main/aasist-l.onnx",
                sizeBytes = 766_114L,
                // No published checksum exists for this file; this hash is
                // the one recorded in the backend MANIFEST.sha256.
                sha256 = "f43f0a638b52846f5d0e630c0a738d10e9306325945127c6f8662d559585f218",
            ),
            ModelSpec(
                key = "whisper_encoder",
                relativePath = "$WHISPER_DIR_NAME/$WHISPER_ENCODER_FILE_NAME",
                url = "https://huggingface.co/$WHISPER_REPO" +
                    "/resolve/$WHISPER_REPO_COMMIT/small-encoder.int8.onnx",
                sizeBytes = 112_442_483L,
                sha256 = WHISPER_ENCODER_SHA256,
            ),
            ModelSpec(
                key = "whisper_decoder",
                relativePath = "$WHISPER_DIR_NAME/$WHISPER_DECODER_FILE_NAME",
                url = "https://huggingface.co/$WHISPER_REPO" +
                    "/resolve/$WHISPER_REPO_COMMIT/small-decoder.int8.onnx",
                sizeBytes = 262_226_114L,
                sha256 = WHISPER_DECODER_SHA256,
            ),
            ModelSpec(
                key = "whisper_tokens",
                relativePath = "$WHISPER_DIR_NAME/$WHISPER_TOKENS_FILE_NAME",
                url = "https://huggingface.co/$WHISPER_REPO" +
                    "/resolve/$WHISPER_REPO_COMMIT/small-tokens.txt",
                sizeBytes = 816_730L,
                sha256 = WHISPER_TOKENS_SHA256,
            ),
        )
    }

    private data class ModelSpec(
        val key: String,
        val relativePath: String,
        val url: String,
        val sizeBytes: Long,
        val sha256: String,
    )
}

/** SHA-256 of a file as a lowercase hex string. */
internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
