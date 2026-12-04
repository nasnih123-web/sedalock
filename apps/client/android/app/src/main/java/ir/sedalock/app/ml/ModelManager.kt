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
//   قرار می‌گیرند و هرگز داخل APK باندل نمی‌شوند (به‌ویژه Whisper که
//   حدود ۱ گیگابایت است).
//
// مدل‌ها (URL و هش‌ها از اسکریپت بک‌اند infra/scripts/fetch_models.sh و
// کارت‌های منتشرشدهٔ Hugging Face برداشته شده‌اند):
//   1) CAM++          ‏28,281,164‏ B — هش منتشرشده (سه منبع مستقل)
//   2) silero_vad v5  ‏2,313,101‏ B — هش فایل v5 (نه v4!)
//   3) AASIST-L       ‏766,114‏ B — هش منتشرشده‌ای ندارد؛ هش زیر همان
//      هشی است که در MANIFEST.sha256 بک‌اند ثبت شده و فقط برای مقایسهٔ
//      آینده است
//   4) Whisper large-v3-turbo int8 (sherpa-ONNX) از ریپوی
//      CHOCHICHO/twirly-whisper-large-v3-turbo-int8:
//        encoder.int8.onnx ‏676,517,811‏ B
//        decoder.int8.onnx ‏361,352,573‏ B
//        tokens.txt        ‏816,730‏ B
//      مجموع ≈ ‏1,038,687,114‏ B ≈ ‏0.97 GiB‏.
//      این ریپو انتخاب شد چون هر سه فایل آن SHA-256 منتشرشده دارند
//      (در کارت ریپو) و خروجی آن با export-onnx.py رسمی sherpa-onnx
//      ساخته شده است. ریپوی متعارف sherpa یعنی
//      csukuangfj/sherpa-onnx-whisper-turbo هش منتشرشدهٔ جداگانه‌ای
//      برای فایل‌هایش ندارد، پس برای دانلودِ قابل‌راستی‌آزمایی انتخاب
//      نشد. اگر مالک ریپوی دیگری را ترجیح دهد، فقط ثابت‌های
//      WHISPER_REPO / WHISPER_*_SHA256 همین فایل عوض می‌شوند.
//
// تصمیم مالک (باز): نگه‌داشتن large-v3-turbo int8 با ردپای ≈۱ گیگابایت،
// یا رفتن سراغ مدل کوچک‌تر sherpa-Whisper (مثلاً tiny/base با چند ده تا
// چند صد مگابایت) که دقت ASR فارسی را پایین می‌آورد. تا وقتی مالک تصمیم
// نگیرد، turbo-int8 همان است که بک‌اند هم استفاده می‌کند و دقت آن با
// تست‌های فاز ۱ (Gate-4) سنجیده شده است.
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
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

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
     * Downloads every missing or corrupt model and verifies all of them
     * with SHA-256. Returns true only if ALL models are present and
     * hash-verified afterwards. Returns false (never throws) on any
     * download / verification failure so the caller can show a Persian
     * retry message. Must be called off the main thread.
     *
     * @param onProgress invoked as (stageName, overallFraction 0f..1f);
     *   stageName is an English file key (e.g. "campplus"); the caller
     *   maps it to a Persian label for display.
     */
    fun ensureModelsLoaded(onProgress: (String, Float) -> Unit): Boolean {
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
                    onProgress(spec.key, doneBytes.toFloat() / totalBytes)
                    download(spec, target) { downloadedThisFile ->
                        val overall =
                            (doneBytes + downloadedThisFile).toFloat() / totalBytes
                        onProgress(spec.key, overall.coerceIn(0f, 1f))
                    }
                    if (!isFileValid(target, spec)) {
                        Log.e(TAG, "verification failed after download: ${spec.relativePath}")
                        return false
                    }
                }
                doneBytes += spec.sizeBytes
                onProgress(spec.key, doneBytes.toFloat() / totalBytes)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "ensureModelsLoaded failed", e)
            false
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
        private const val WHISPER_DIR_NAME = "whisper-large-v3-turbo-int8"
        private const val TMP_SUFFIX = ".tmp"
        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val BUFFER_SIZE = 64 * 1024

        /** Voiceprint model version string sent to the server on sync. */
        const val MODEL_VERSION = "3dspeaker_campplus_zh_en_16k_v1"

        /**
         * R1 (2026-12-04): total on-device download for the full model
         * set (sum of ALL_SPECS): 1,070,047,493 bytes ≈ 1.07 GB
         * (≈ 0.997 GiB). Whisper int8 alone is 1,038,687,114 bytes
         * (≈ 0.97 GiB). This is DOWNLOAD size on first enrollment;
         * runtime RAM is separate and was NOT measured on a device here
         * — no runtime measurement is possible in this VM, and the RAM
         * cost of holding the Whisper encoder+decoder plus CAM++/VAD/
         * AASIST sessions at once is unmeasured until an on-device run.
         * Keep the download on Wi‑Fi / unmetered connections where the
         * caller can choose; the guard never pulls models silently
         * (GuardService stops itself when models are not ready).
         */
        const val TOTAL_DOWNLOAD_BYTES = 1_070_047_493L

        const val CAMPPLUS_FILE_NAME = "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
        const val VAD_FILE_NAME = "silero_vad.onnx"
        const val ANTI_SPOOF_FILE_NAME = "aasist_l.onnx"
        const val WHISPER_ENCODER_FILE_NAME = "encoder.int8.onnx"
        const val WHISPER_DECODER_FILE_NAME = "decoder.int8.onnx"
        const val WHISPER_TOKENS_FILE_NAME = "tokens.txt"

        /**
         * Sherpa-compatible Whisper export used on-device. Configurable:
         * changing the repo means updating the three SHA-256 constants
         * below to the hashes published by the new repo — downloads fail
         * closed on any mismatch, so a stale hash can never silently load
         * a different model.
         */
        const val WHISPER_REPO = "CHOCHICHO/twirly-whisper-large-v3-turbo-int8"
        const val WHISPER_ENCODER_SHA256 =
            "ca6d11c9c48163fc5643743b86a70751536ef3cbb9f3d4b87bff6b1fec9be302"
        const val WHISPER_DECODER_SHA256 =
            "3724fb420901b37e1015d99e10efa78e6df6bd3831c7889fcb9db2d81fe6ca31"
        const val WHISPER_TOKENS_SHA256 =
            "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"

        @Volatile
        private var instance: ModelManager? = null

        fun get(context: Context): ModelManager =
            instance ?: synchronized(this) {
                instance ?: ModelManager(context).also { instance = it }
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
                    "/resolve/main/$WHISPER_ENCODER_FILE_NAME",
                sizeBytes = 676_517_811L,
                sha256 = WHISPER_ENCODER_SHA256,
            ),
            ModelSpec(
                key = "whisper_decoder",
                relativePath = "$WHISPER_DIR_NAME/$WHISPER_DECODER_FILE_NAME",
                url = "https://huggingface.co/$WHISPER_REPO" +
                    "/resolve/main/$WHISPER_DECODER_FILE_NAME",
                sizeBytes = 361_352_573L,
                sha256 = WHISPER_DECODER_SHA256,
            ),
            ModelSpec(
                key = "whisper_tokens",
                relativePath = "$WHISPER_DIR_NAME/$WHISPER_TOKENS_FILE_NAME",
                url = "https://huggingface.co/$WHISPER_REPO" +
                    "/resolve/main/$WHISPER_TOKENS_FILE_NAME",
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
