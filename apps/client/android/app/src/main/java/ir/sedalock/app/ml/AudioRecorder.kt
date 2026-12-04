package ir.sedalock.app.ml

// SedaLock — AudioRecorder (16 kHz mono PCM16 microphone capture).
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است.
//
// ضبط خام با MIC (بدون پردازش صوتی): نمونه‌ها همان چیزی‌اند که موتورهای
// ML می‌بینند و ثبت اثر صدا هم با همین ضبط انجام می‌شود، پس ثبت و
// راستی‌آزمایی شرایط یکسانی دارند. منبع VOICE_RECOGNITION عمداً
// انتخاب نشد چون پردازش داخلی آن (حذف نویز/AGC) بردار گوینده را نسبت
// به صدای خام تغییر می‌دهد.
//
// مجوز: این کلاس هیچ مجوزی درخواست نمی‌کند — درخواست RECORD_AUDIO کار
// پلاگین (Worker C) است. اگر مجوز داده نشده باشد، AudioRecord با
// SecurityException شکست می‌خورد و اینجا به خطای فارسی واضح تبدیل
// می‌شود.
//
// AudioRecord در همهٔ مسیرها آزاد می‌شود (finally: stop + release).

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/** One captured sample: float mono 16 kHz samples in [-1, 1]. */
data class RecordedSample(
    val samples: FloatArray,
    val durationMs: Long,
    val rmsEnergy: Float,
)

class AudioRecorder {

    /**
     * Records for up to [maxDurationMs] milliseconds and returns the
     * captured audio. [onLevel] is called roughly every 100 ms with the
     * RMS of the latest chunk so the UI can show a live level meter.
     *
     * Throws IllegalStateException with a Persian message when the
     * microphone is unavailable, busy, or permission was not granted.
     * This is a blocking call — run it off the main thread.
     */
    fun recordSample(
        maxDurationMs: Long,
        onLevel: (rms: Float) -> Unit,
    ): RecordedSample {
        require(maxDurationMs > 0) { "مدت ضبط باید مثبت باشد" }
        val sampleRate = AudioUtils.SAMPLE_RATE
        val minBufferSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferSize <= 0) {
            throw IllegalStateException(
                "میکروفون در این دستگاه در دسترس نیست",
            )
        }
        // Read in ~100 ms chunks; buffer comfortably larger than one chunk.
        val chunkSamples = sampleRate / 10
        val bufferSize = maxOf(minBufferSize, chunkSamples * 2 * 2)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        } catch (e: SecurityException) {
            throw IllegalStateException(
                "دسترسی به میکروفون داده نشده است؛ مجوز ضبط صدا را فعال کنید",
                e,
            )
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException(
                "میکروفون در این دستگاه در دسترس نیست",
                e,
            )
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException(
                "میکروفون راه‌اندازی نشد؛ شاید برنامهٔ دیگری آن را گرفته باشد",
            )
        }
        val maxSamples = ((maxDurationMs * sampleRate) / 1000).toInt()
        val pcm = ShortArray(chunkSamples)
        val collected = ArrayList<Float>(maxSamples)
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException(
                    "ضبط صدا شروع نشد؛ میکروفون در دسترس نیست",
                )
            }
            while (collected.size < maxSamples) {
                val toRead = minOf(chunkSamples, maxSamples - collected.size)
                val read = record.read(pcm, 0, toRead)
                if (read < 0) {
                    throw IllegalStateException(
                        "خطا در خواندن میکروفون (کد $read)",
                    )
                }
                if (read == 0) continue
                val chunk = FloatArray(read) { i -> pcm[i] / 32768f }
                onLevel(AudioUtils.rmsEnergy(chunk))
                for (s in chunk) collected.add(s)
            }
        } finally {
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            } catch (_: IllegalStateException) {
                // Already stopped; release below still runs.
            }
            record.release()
        }
        val samples = collected.toFloatArray()
        val durationMs = (samples.size * 1000L) / sampleRate
        return RecordedSample(
            samples = samples,
            durationMs = durationMs,
            rmsEnergy = AudioUtils.rmsEnergy(samples),
        )
    }
}
