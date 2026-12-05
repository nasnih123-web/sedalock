package ir.sedalock.app.lock

// SedaLock — GuardService + GuardEventBus.
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است.
//
// Foreground service that listens on the microphone for the owner's
// voice-lock command and locks the screen when the on-device pipeline
// passes. Fail-closed throughout:
//
//   - Never locks without a PASS from VerifyPipeline (the pipeline
//     itself runs the server gate order: RMS >= 0.01 -> VAD speech
//     1.2–10.0 s -> AASIST-L bonafide >= 0.60 -> ASR word similarity
//     >= 0.80 -> speaker cosine >= threshold).
//   - Never runs when no local voiceprint exists: start with a null
//     centroid logs, posts SERVICE_STOPPED and stops. If the voiceprint
//     disappears mid-run, the next segment stops the guard the same way.
//   - A PASS still goes through LockEngine's 30 s guard (LockEngine
//     suppresses the lock and no audit row is written for the
//     suppression — it is not a failure).
//   - Signal-quality rejections (TOO_QUIET / DURATION_INVALID) write
//     no audit row, exactly like the server (lock_pipeline.py: "No
//     event row: no LockEvent outcome enum value fits").
//   - A missing model, a failed config read or a verification exception
//     never produces a lock and never fakes a PASS; the segment is
//     dropped and the next segment retries.
//
// SEAM — Worker C (TrustStore, does NOT exist on disk yet):
//   GuardService reads the guard config via
//   `ir.sedalock.app.fcm.TrustStore.getGuardConfig(context)`, which must
//   return a GuardConfig with (lockMode: LockMode, threshold: Float,
//   customPhraseFa: String, centroid: FloatArray?). The config is
//   re-read for every verification segment, so a threshold / phrase /
//   voiceprint change applies without restarting the guard. Until
//   Worker C lands TrustStore, this file cannot compile — that is
//   expected and flagged in the Phase-3 report; do NOT invent a second
//   storage class for the guard config.
//
// SEAM — microphone capture (AudioRecorder DOES exist on disk:
//   ir.sedalock.app.ml.AudioRecorder, Worker A. An earlier version of
//   this header claimed it did not exist; that was wrong. GuardService
//   still captures with android.media.AudioRecord directly (16 kHz
//   mono PCM16, the format VerifyPipeline requires) — the platform
//   primitive any AudioRecorder would wrap. Consolidating onto
//   AudioRecorder is optional future cleanup; nothing here depends on
//   it either way.)
//
// Wiring that IS real (Worker A, read on disk):
//   - VerifyPipeline.create(context, expectedPhrase).verify(samples,
//     centroid, threshold) -> VerifyResult(outcome, rms,
//     speechDurationSeconds, bonafideProb, transcript,
//     phraseSimilarity, cosineScore).
//   - AudioUtils.SAMPLE_RATE == 16000, pcm16ToFloat, rmsEnergy.
//   - Speaker cosine threshold default 0.65 (VerifyPipeline
//     DEFAULT_SPEAKER_THRESHOLD); the live value comes from TrustStore.
//
// R2 §4 (performance, working tree only, NOT_VERIFIED — no Android SDK
// in this VM): bounded verify queue (capacity 2, drop-oldest, never
// blocks the recorder), 30 s segment expiry, busy-flag single-pipeline
// guard, stop-epoch + queue purge on stop, allocation-free capture loop
// (reused float scratch buffer; only speech chunks are copied), and a
// per-verify timing summary line. Gate order, thresholds and
// fail-closed behaviour are unchanged.

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ir.sedalock.app.MainActivity
import ir.sedalock.app.R
import ir.sedalock.app.fcm.TrustStore
import ir.sedalock.app.ml.AudioUtils
import ir.sedalock.app.ml.ModelManager
import ir.sedalock.app.ml.VerifyOutcome
import ir.sedalock.app.ml.VerifyPipeline
import ir.sedalock.app.ml.VerifyResult
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * In-process bus for guard events. Worker C's VoiceLock plugin
 * subscribes with [addListener] and forwards to the TS bridge
 * (`onAudioLevel` / `onGuardEvent`). Listeners run on the thread that
 * posts; each listener is invoked inside try/catch so one bad listener
 * cannot break the guard loop or the others.
 *
 * NOTE: the TS `GuardEventType` union is
 * MATCH_LOCKED | REJECTED_SPEAKER | REJECTED_PHRASE | SERVICE_STOPPED.
 * REJECTED_SPOOF is posted here too (the audit sheet already labels
 * it) — Worker C should extend the TS union to include it; until then
 * it still flows through as a plain string at runtime.
 */
object GuardEventBus {

    /** Receives both audio-level and guard-event callbacks. */
    interface GuardEventListener {
        fun onAudioLevel(rms: Float, isSpeech: Boolean)
        fun onGuardEvent(type: String, score: Float?, transcript: String?)
    }

    private val listeners = mutableSetOf<GuardEventListener>()
    private val listenersLock = Any()

    fun addListener(listener: GuardEventListener) {
        synchronized(listenersLock) { listeners.add(listener) }
    }

    fun removeListener(listener: GuardEventListener) {
        synchronized(listenersLock) { listeners.remove(listener) }
    }

    fun postAudioLevel(rms: Float, isSpeech: Boolean) {
        snapshot().forEach { listener ->
            runCatching { listener.onAudioLevel(rms, isSpeech) }
                .onFailure { e -> Log.w(TAG, "AudioLevel listener failed", e) }
        }
    }

    fun postGuardEvent(type: String, score: Float?, transcript: String?) {
        snapshot().forEach { listener ->
            runCatching { listener.onGuardEvent(type, score, transcript) }
                .onFailure { e -> Log.w(TAG, "GuardEvent listener failed", e) }
        }
    }

    private fun snapshot(): List<GuardEventListener> =
        synchronized(listenersLock) { listeners.toList() }

    private const val TAG = "SedaLockBus"
}

class GuardService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * R2 §4 — verify executor: ONE worker thread (never two verify
     * pipelines concurrently) with a BOUNDED queue. When the queue is
     * full the OLDEST queued segment is dropped (never block the
     * recorder thread) — see [dropOldestHandler]. Drops are counted
     * and logged; the counters are diagnostics only, never gate input.
     */
    private var verifyExecutor: ThreadPoolExecutor? = null

    /** Segments dropped because the verify queue was full (oldest-first). */
    private val droppedQueueSegments = AtomicInteger(0)
    /** Segments dropped because they waited longer than MAX_SEGMENT_AGE_MS. */
    private val droppedExpiredSegments = AtomicInteger(0)
    /** Segments dropped because they were queued before a guard stop. */
    private val droppedStaleSegments = AtomicInteger(0)
    /** Queued segments cleared by a guard stop. */
    private val droppedOnStopSegments = AtomicInteger(0)
    /** Second-pipeline attempts suppressed by the busy flag (expect 0). */
    private val duplicateVerifySuppressed = AtomicInteger(0)

    /**
     * R2 §4 — busy flag: at most one verify pipeline runs at a time.
     * The single-thread executor already serializes, but the flag is a
     * defense-in-depth invariant: even if the executor is ever
     * reconfigured, a second trigger can never start a duplicate
     * pipeline. Set/cleared only inside [verifySegment].
     */
    private val verifyBusy = AtomicBoolean(false)

    /**
     * R2 §4 — stop epoch. Bumped on every [stopListening]; each queued
     * segment records the epoch at submit time, and [verifySegment]
     * drops anything from an older epoch, so no segment queued before
     * a stop can ever run the gates (or lock) after it.
     */
    private val segmentEpoch = AtomicInteger(0)

    /**
     * R2 §4 — rejection handler for the bounded verify queue. Runs on
     * the submitting (capture) thread, never blocks it: poll the oldest
     * queued segment and offer the new task in its place. If the
     * executor is shut down, the segment is counted as dropped.
     */
    private val dropOldestHandler = RejectedExecutionHandler { task, executor ->
        if (executor.isShutdown) {
            droppedQueueSegments.incrementAndGet()
            return@RejectedExecutionHandler
        }
        val dropped = executor.queue.poll()
        if (dropped != null) {
            val total = droppedQueueSegments.incrementAndGet()
            Log.w(
                TAG,
                "Verify queue full (capacity=$VERIFY_QUEUE_CAPACITY) — " +
                    "dropped oldest queued segment (total dropped=$total)",
            )
        }
        if (!executor.queue.offer(task)) {
            val total = droppedQueueSegments.incrementAndGet()
            Log.w(
                TAG,
                "Verify queue still full — dropped new segment " +
                    "(total dropped=$total)",
            )
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile
    private var capturing = false
    @Volatile
    private var listening = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        verifyExecutor = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(VERIFY_QUEUE_CAPACITY),
            dropOldestHandler,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val wasListening = listening
                stopListening()
                // The armed flag is cleared ONLY by an explicit stop.
                // It is deliberately not cleared in stopListening():
                // a system kill (START_STICKY restart) or a terminal
                // failure (no voiceprint / mic error) must not silently
                // disarm the guard — only the user stops it for good.
                setArmed(false)
                // An explicit stop also resolves a pending re-activation
                // prompt: the user chose "off", not "activate later".
                clearNeedsUserActivation(this)
                if (wasListening) {
                    // Explicit stop only: a stop requested while the guard
                    // never listened (e.g. stop on a fresh install) writes
                    // no spurious SERVICE_STOPPED row.
                    auditServiceStopped()
                    GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (listening) return START_STICKY
                if (!startForegroundIfNeeded()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startListening()
                return START_STICKY
            }
            else -> {
                // Null intent: the system restarted us after a kill
                // (START_STICKY). Re-arm only if the guard was armed
                // when it died; otherwise stop quietly.
                // NOTE (R1 §7): this is a restart after a system kill
                // while the guard was already running — NOT a boot
                // auto-start. After a reboot the service is dead and
                // only the boot receiver could start it; the receiver
                // never starts it (it only sets
                // GUARD_NEEDS_USER_ACTIVATION). A force-stopped app is
                // never restarted by the system at all.
                if (!isArmed(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (listening) return START_STICKY
                if (!startForegroundIfNeeded()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startListening()
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopListening()
        verifyExecutor?.shutdown()
        verifyExecutor = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Start / stop
    // ------------------------------------------------------------------

    private fun startListening() {
        // R1 §7 — permission pre-checks BEFORE the foreground service
        // starts listening: RECORD_AUDIO, FOREGROUND_SERVICE_MICROPHONE
        // and POST_NOTIFICATIONS (API 33+, without which startForeground
        // itself is refused). A missing grant stops the guard here with
        // SERVICE_STOPPED — it never starts the mic unpermissioned and
        // never relies on the startForeground exception alone.
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "Mic permission not granted — guard will not listen")
            auditServiceStopped()
            GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
            stopSelf()
            return
        }
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "Foreground-service microphone permission not granted — guard will not listen")
            auditServiceStopped()
            GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
            stopSelf()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "Notification permission not granted — guard will not listen")
            auditServiceStopped()
            GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
            stopSelf()
            return
        }

        // Fail-closed on config: without a stored voiceprint the guard
        // must not listen at all. (VerifyPipeline would also return
        // REJECTED_SPEAKER for a null centroid, but the guard never
        // gets that far — no mic, no segments, no audit spam.)
        val config = try {
            TrustStore.getGuardConfig(applicationContext)
        } catch (e: Exception) {
            Log.e(TAG, "Guard config read failed — guard will not listen", e)
            auditServiceStopped()
            GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
            stopSelf()
            return
        }
        if (config.centroid == null) {
            Log.w(TAG, "No local voiceprint — guard will not listen")
            auditServiceStopped()
            GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
            stopSelf()
            return
        }

        // Coordinator fix: fail-closed on models. Without the downloaded
        // models VerifyPipeline.create() throws on every segment and the
        // guard would spin the mic forever dropping segments. The models
        // are downloaded via the enrollment flow (VoiceLockPlugin); the
        // guard never pulls ~1 GB silently in the background.
        if (!ModelManager.get(applicationContext).isReady()) {
            Log.w(TAG, "ML models not ready — guard will not listen")
            auditServiceStopped()
            GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
            stopSelf()
            return
        }

        acquireWakeLock()
        try {
            startCapture()
        } catch (e: SecurityException) {
            Log.e(TAG, "Mic capture failed (permission revoked?)", e)
            releaseWakeLock()
            auditServiceStopped()
            GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
            stopSelf()
            return
        } catch (e: IllegalStateException) {
            Log.e(TAG, "Mic capture failed (device busy?)", e)
            releaseWakeLock()
            auditServiceStopped()
            GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
            stopSelf()
            return
        }
        listening = true
        isRunningFlag.set(true)
        setArmed(true)
        // The user re-activated the guard (e.g. after a reboot that set
        // GUARD_NEEDS_USER_ACTIVATION): the activation prompt is done.
        clearNeedsUserActivation(this)
        Log.i(TAG, "Guard listening (mode=${config.lockMode.apiValue})")
    }

    private fun stopListening() {
        listening = false
        isRunningFlag.set(false)
        // NOTE: the armed flag is NOT cleared here — see ACTION_STOP.
        // R2 §4 — stop means stop: no segment queued before this stop
        // may run the gates afterwards. Bump the epoch (verifySegment
        // drops anything from an older epoch) and drain the pending
        // queue so the executor does not chew through a stale backlog
        // after the mic is off. A verify already running is NOT
        // interrupted mid-run (interrupting native ONNX inference is
        // unsafe); it finishes, but handleVerifyResult discards its
        // result because listening is false — a stale PASS can never
        // lock after a stop.
        segmentEpoch.incrementAndGet()
        verifyExecutor?.let { executor ->
            val pending = executor.queue.size
            if (pending > 0) {
                executor.queue.clear()
                droppedOnStopSegments.addAndGet(pending)
                Log.i(TAG, "Guard stopped — cleared $pending queued segment(s)")
            }
        }
        stopCapture()
        releaseWakeLock()
    }

    // ------------------------------------------------------------------
    // Foreground notification
    // ------------------------------------------------------------------

    /**
     * Promotes the service to foreground. Returns false when the
     * platform refuses (e.g. POST_NOTIFICATIONS missing on API 33+,
     * which throws SecurityException for targetSdk 33+) — the caller
     * then stops the service instead of crashing.
     */
    private fun startForegroundIfNeeded(): Boolean {
        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "startForeground refused (notification permission?)", e)
            false
        }
    }

    private fun buildNotification(): Notification {
        val openApp = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // R1 §7 — the persistent notification carries a stop button:
        // the user can stop the guard from the notification shade
        // without opening the app.
        val stopIntent = Intent(this, GuardService::class.java)
            .setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.guard_notification_title))
            .setContentText(getString(R.string.guard_notification_text))
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(contentIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.guard_notification_stop_action),
                stopPendingIntent,
            )
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.guard_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.guard_notification_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    // ------------------------------------------------------------------
    // WakeLock
    // ------------------------------------------------------------------

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SedaLock:GuardWakeLock",
        ).also { lock ->
            lock.acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                runCatching { lock.release() }
                    .onFailure { e -> Log.w(TAG, "WakeLock release failed", e) }
            }
        }
        wakeLock = null
    }

    // ------------------------------------------------------------------
    // Microphone capture (AudioRecord; see the file-header seam note)
    // ------------------------------------------------------------------

    private fun startCapture() {
        val minBuffer = AudioRecord.getMinBufferSize(
            AudioUtils.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            throw IllegalStateException("نرخ نمونه‌برداری ۱۶ کیلوهرتز پشتیبانی نمی‌شود")
        }
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            AudioUtils.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuffer * 4,
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("ضبط صدا آماده نشد")
        }
        audioRecord = recorder
        capturing = true
        recorder.startRecording()
        captureThread = Thread({ captureLoop(recorder) }, "SedaLockCapture")
            .also { it.start() }
    }

    private fun stopCapture() {
        capturing = false
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
            // Already stopped, or never started — ignore.
        }
        try {
            captureThread?.join(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
            // Already released — ignore.
        }
        audioRecord = null
        captureThread = null
    }

    /**
     * Reads 100 ms PCM16 chunks, posts audio levels, and accumulates
     * speech chunks into a segment. A segment ends after 700 ms of
     * silence or at the 10 s cap, and is then handed to the verify
     * executor. Silence is never appended to a segment. A segment is
     * verified only if it contains at least 1 s of speech-level audio;
     * shorter blips are dropped silently (they could never pass the
     * pipeline's 1.2 s VAD gate anyway).
     */
    private fun captureLoop(recorder: AudioRecord) {
        val chunk = ShortArray(CHUNK_SAMPLES)
        // R2 §4 — reused scratch buffer: the PCM16 -> float conversion
        // and the RMS run in place over this buffer, so a silence chunk
        // allocates NOTHING (previously every 100 ms chunk allocated a
        // ShortArray copy AND a FloatArray). Only chunks that actually
        // join a segment are copied (floatChunk.copyOf(read)) — a stored
        // chunk must own its samples, the scratch buffer is overwritten
        // on the next read. RMS here is the same formula as
        // AudioUtils.rmsEnergy (sqrt of mean of squares, double
        // precision), so the speech threshold sees identical values.
        val floatChunk = FloatArray(CHUNK_SAMPLES)
        val segment = ArrayList<FloatArray>()
        var segmentSamples = 0
        var speechSamples = 0
        var silenceMs = 0L
        var lastLevelPostMs = 0L
        var errored = false
        while (capturing) {
            val read = try {
                recorder.read(chunk, 0, chunk.size)
            } catch (e: Exception) {
                Log.e(TAG, "Mic read failed", e)
                errored = true
                break
            }
            if (read < 0) {
                Log.e(TAG, "Mic read error: $read")
                errored = true
                break
            }
            if (read == 0) continue
            for (i in 0 until read) {
                floatChunk[i] = chunk[i] / 32768f
            }
            var sumSq = 0.0
            for (i in 0 until read) {
                val v = floatChunk[i].toDouble()
                sumSq += v * v
            }
            val rms = sqrt(sumSq / read).toFloat()
            val isSpeech = rms >= SPEECH_RMS_THRESHOLD
            val now = SystemClock.elapsedRealtime()
            if (now - lastLevelPostMs >= AUDIO_LEVEL_INTERVAL_MS) {
                lastLevelPostMs = now
                // R2 §4 — the level path is unchanged and stays cheap:
                // in-place conversion + inline RMS, no allocation, no
                // queue/busy-flag work on this path.
                GuardEventBus.postAudioLevel(rms, isSpeech)
            }
            val chunkDurationMs = read * 1000L / AudioUtils.SAMPLE_RATE
            if (isSpeech) {
                segment.add(floatChunk.copyOf(read))
                segmentSamples += read
                speechSamples += read
                silenceMs = 0L
                if (segmentSamples >= MAX_SEGMENT_SAMPLES) {
                    submitSegment(segment, speechSamples)
                    segment.clear()
                    segmentSamples = 0
                    speechSamples = 0
                    silenceMs = 0L
                }
            } else if (segmentSamples > 0) {
                silenceMs += chunkDurationMs
                if (silenceMs >= SILENCE_GAP_MS) {
                    submitSegment(segment, speechSamples)
                    segment.clear()
                    segmentSamples = 0
                    speechSamples = 0
                    silenceMs = 0L
                }
            }
        }
        if (errored && capturing) {
            // The loop died on its own (mic revoked / device error).
            // Fail closed: stop the guard rather than spinning silent.
            mainHandler.post { handleCaptureError() }
        }
    }

    /**
     * R2 §4 — one queued segment: the samples plus the enqueue time
     * and the stop epoch at submit time. The epoch lets verifySegment
     * drop anything queued before a guard stop; the timestamp lets it
     * drop anything that waited too long (a burst backlog must not run
     * stale audio through the gates).
     */
    private data class QueuedSegment(
        val samples: FloatArray,
        val enqueuedAtMs: Long,
        val epoch: Int,
    )

    private fun submitSegment(chunks: List<FloatArray>, speechSamples: Int) {
        if (speechSamples < MIN_SPEECH_SAMPLES) return
        val total = chunks.sumOf { it.size }
        val samples = FloatArray(total)
        var pos = 0
        for (chunk in chunks) {
            chunk.copyInto(samples, pos)
            pos += chunk.size
        }
        // One contiguous copy per segment is unavoidable: the pipeline
        // takes a single FloatArray. Everything before this point is
        // allocation-free except the speech chunks themselves.
        val executor = verifyExecutor
        if (executor == null || executor.isShutdown) {
            droppedQueueSegments.incrementAndGet()
            Log.w(TAG, "Verify executor unavailable — segment dropped")
            return
        }
        val queued = QueuedSegment(
            samples = samples,
            enqueuedAtMs = SystemClock.elapsedRealtime(),
            epoch = segmentEpoch.get(),
        )
        // Bounded queue: when full, dropOldestHandler drops the oldest
        // queued segment on this (capture) thread — the recorder is
        // never blocked waiting for inference.
        executor.execute { verifySegment(queued) }
    }

    private fun handleCaptureError() {
        if (!listening) return
        Log.e(TAG, "Microphone capture failed — stopping guard")
        auditServiceStopped()
        GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
        stopListening()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------------
    // Verification (runs on the single verify executor thread)
    // ------------------------------------------------------------------

    /**
     * R2 §4 — verify gatekeeper (runs on the single verify executor
     * thread). Drops, in order, segments that arrived after a stop,
     * segments older than MAX_SEGMENT_AGE_MS, and any second pipeline
     * while one is already running. Only a fresh, in-epoch segment
     * reaches [verifySegmentNow]. None of these drops can change a
     * lock decision: a dropped segment simply never produces a result.
     */
    private fun verifySegment(queued: QueuedSegment) {
        if (!listening) {
            droppedStaleSegments.incrementAndGet()
            return
        }
        if (queued.epoch != segmentEpoch.get()) {
            droppedStaleSegments.incrementAndGet()
            Log.i(TAG, "Dropping stale segment (queued before guard stop)")
            return
        }
        val ageMs = SystemClock.elapsedRealtime() - queued.enqueuedAtMs
        if (ageMs > MAX_SEGMENT_AGE_MS) {
            val total = droppedExpiredSegments.incrementAndGet()
            Log.w(
                TAG,
                "Dropping expired segment (age=${ageMs}ms > " +
                    "${MAX_SEGMENT_AGE_MS}ms; total expired=$total)",
            )
            return
        }
        if (!verifyBusy.compareAndSet(false, true)) {
            val total = duplicateVerifySuppressed.incrementAndGet()
            Log.w(
                TAG,
                "Duplicate verify suppressed — a pipeline is already " +
                    "running (total suppressed=$total)",
            )
            return
        }
        try {
            verifySegmentNow(queued.samples)
        } finally {
            verifyBusy.set(false)
        }
    }

    private fun verifySegmentNow(samples: FloatArray) {
        val appContext = applicationContext
        val config = try {
            TrustStore.getGuardConfig(appContext)
        } catch (e: Exception) {
            Log.e(TAG, "Guard config read failed during verify", e)
            return
        }
        val centroid = config.centroid
        if (centroid == null) {
            Log.w(TAG, "Local voiceprint disappeared — stopping guard")
            mainHandler.post {
                if (listening) {
                    auditServiceStopped()
                    GuardEventBus.postGuardEvent("SERVICE_STOPPED", null, null)
                    stopListening()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            return
        }
        val pipeline = try {
            VerifyPipeline.create(appContext, config.customPhraseFa)
        } catch (e: Exception) {
            // Missing model etc. — fail closed, drop this segment; the
            // next segment retries. Never a lock, never a fake PASS.
            Log.e(TAG, "VerifyPipeline unavailable", e)
            return
        }
        // R2 §4 — per-gate timing, one summary line per verify (the
        // listener is null in unit tests, so the pipeline stays
        // android-free and VerifyPipelineTest is unaffected).
        pipeline.onTiming = { result, timings ->
            Log.i(
                TAG,
                "verify outcome=${result.outcome} mode=${result.verifyMode} " +
                    "total=${timings.totalMs}ms rms=${timings.rmsMs}ms " +
                    "vad=${timings.vadMs}ms spoof=${timings.spoofMs}ms " +
                    "asr=${timings.asrMs}ms speaker=${timings.speakerMs}ms",
            )
        }
        val result = try {
            pipeline.verify(samples, centroid, config.similarityThreshold)
        } catch (e: Exception) {
            Log.e(TAG, "Verification failed", e)
            return
        }
        handleVerifyResult(result, config.lockMode)
    }

    private fun handleVerifyResult(
        result: VerifyResult,
        lockMode: LockMode,
    ) {
        // The guard may have been stopped while this segment was being
        // verified on the executor thread: a stale PASS must not lock
        // the phone after an explicit stop.
        if (!listening) return
        val appContext = applicationContext
        when (result.outcome) {
            VerifyOutcome.PASS -> {
                val score = result.cosineScore
                if (!LockEngine.canLockNow(appContext)) {
                    Log.i(TAG, "PASS but within 30 s guard window — lock suppressed")
                    return
                }
                try {
                    val lockResult = LockEngine.lockNow(appContext, lockMode)
                    when {
                        lockResult.locked -> {
                            audit("MATCH_LOCKED", score, phraseMatched = true)
                            GuardEventBus.postGuardEvent(
                                "MATCH_LOCKED",
                                score,
                                result.transcript,
                            )
                        }
                        // Accessibility dispatch: NOT a lock yet. The
                        // service resolves LOCK_API_INVOKED to
                        // LOCK_ACKED / LOCK_FAILED and audits the
                        // terminal outcome itself — nothing is audited
                        // here, or a dispatched lock would be counted
                        // as locked before it happened.
                        lockResult.state == LockEngine.LockState.LOCK_API_INVOKED -> {
                            Log.i(
                                TAG,
                                "PASS dispatched via accessibility — " +
                                    "awaiting service confirmation",
                            )
                        }
                        lockResult.state == LockEngine.LockState.GUARD_ACTIVE -> {
                            Log.i(TAG, "PASS but guard window closed in between — suppressed")
                        }
                        else -> {
                            Log.e(
                                TAG,
                                "Lock failed: ${lockResult.state} " +
                                    "${lockResult.messageFa}",
                            )
                            audit("LOCK_FAILED", score, phraseMatched = true)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Lock failed", e)
                    audit("LOCK_FAILED", score, phraseMatched = true)
                }
            }
            VerifyOutcome.REJECTED_SPOOF -> {
                audit("REJECTED_SPOOF", null, phraseMatched = false)
                GuardEventBus.postGuardEvent(
                    "REJECTED_SPOOF",
                    null,
                    result.transcript,
                )
            }
            VerifyOutcome.REJECTED_PHRASE -> {
                audit("REJECTED_PHRASE", null, phraseMatched = false)
                GuardEventBus.postGuardEvent(
                    "REJECTED_PHRASE",
                    null,
                    result.transcript,
                )
            }
            VerifyOutcome.REJECTED_SPEAKER -> {
                audit("REJECTED_SPEAKER", result.cosineScore, phraseMatched = true)
                GuardEventBus.postGuardEvent(
                    "REJECTED_SPEAKER",
                    result.cosineScore,
                    result.transcript,
                )
            }
            VerifyOutcome.TOO_QUIET, VerifyOutcome.DURATION_INVALID -> {
                // Signal-quality rejection: no audit row, like the server.
                Log.d(TAG, "Segment rejected by signal gate: ${result.outcome}")
            }
        }
    }

    // ------------------------------------------------------------------
    // Audit helpers + armed flag
    // ------------------------------------------------------------------

    private fun audit(outcome: String, score: Float?, phraseMatched: Boolean) {
        AuditLogStore.log(
            applicationContext,
            AuditLogStore.create(
                source = "ambient",
                outcome = outcome,
                cosineScore = score,
                phraseMatched = phraseMatched,
            ),
        )
    }

    private fun auditServiceStopped() {
        AuditLogStore.log(
            applicationContext,
            AuditLogStore.create(source = "manual", outcome = "SERVICE_STOPPED"),
        )
    }

    private fun setArmed(armed: Boolean) {
        applicationContext.getSharedPreferences(ARMED_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_GUARD_ARMED, armed).apply()
    }

    companion object {
        private const val TAG = "SedaLockGuard"

        const val ACTION_START = "ir.sedalock.app.lock.ACTION_START_GUARD"
        const val ACTION_STOP = "ir.sedalock.app.lock.ACTION_STOP_GUARD"

        private const val CHANNEL_ID = "sedalock_guard"
        private const val NOTIFICATION_ID = 1001

        private const val ARMED_PREFS = "sedalock_guard_state"
        private const val KEY_GUARD_ARMED = "guard_armed"
        /**
         * R1 §7 — set by the boot receiver when the guard was armed at
         * reboot time. The guard does NOT auto-start after a restart:
         * this persisted flag is how the UI learns the guard is waiting
         * for the user to re-activate it. Cleared when the guard starts
         * listening again (user re-activation) or when the user
         * explicitly stops the guard.
         */
        private const val KEY_GUARD_NEEDS_ACTIVATION = "guard_needs_user_activation"

        /** 100 ms of 16 kHz audio per read chunk. */
        private const val CHUNK_SAMPLES = 1600
        /** Longest segment handed to the pipeline (10 s of audio). */
        private const val MAX_SEGMENT_SAMPLES = 160_000
        /** Minimum speech-level audio in a segment before verifying (1 s). */
        private const val MIN_SPEECH_SAMPLES = 16_000
        /** Silence after speech that ends a segment. */
        private const val SILENCE_GAP_MS = 700L
        /** RMS at/above this counts as speech for the level UI (TS: 0.02). */
        private const val SPEECH_RMS_THRESHOLD = 0.02f
        /** Minimum interval between onAudioLevel posts (TS: 80 ms). */
        private const val AUDIO_LEVEL_INTERVAL_MS = 80L

        /**
         * R2 §4 — max segments waiting for verification, excluding the
         * one currently running. 2 is enough for the normal cadence
         * (one segment per speech burst) while bounding the backlog to
         * ~2 verifies; anything beyond that is older audio the user has
         * already moved past, and drop-oldest keeps the freshest.
         */
        private const val VERIFY_QUEUE_CAPACITY = 2

        /**
         * R2 §4 — max age of a queued segment. A segment that waited
         * longer than this is stale audio (the speaker has finished and
         * moved on) and is dropped before inference instead of running
         * a burst backlog through the gates.
         */
        private const val MAX_SEGMENT_AGE_MS = 30_000L

        private val isRunningFlag = AtomicBoolean(false)

        /** True while the service instance is listening. */
        val isRunning: Boolean get() = isRunningFlag.get()

        /**
         * Starts the guard. Idempotent: a second call while listening
         * is a no-op.
         */
        fun start(context: Context) {
            if (isRunningFlag.get()) return
            val intent = Intent(context, GuardService::class.java)
                .setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * Stops the guard. Idempotent: safe to call when it is not
         * running (the stop intent is still delivered so a stale
         * instance always ends up stopped).
         */
        fun stop(context: Context) {
            val intent = Intent(context, GuardService::class.java)
                .setAction(ACTION_STOP)
            context.startService(intent)
        }

        /** True when the user last armed the guard and has not explicitly stopped it since. */
        fun isArmed(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(ARMED_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_GUARD_ARMED, false)

        /**
         * True when a reboot (or app update) left an armed guard waiting
         * for the user to re-activate it. The UI reads this via
         * getGuardStatus and prompts the user; the guard never starts
         * itself from this state.
         */
        fun needsUserActivation(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(ARMED_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_GUARD_NEEDS_ACTIVATION, false)

        /** Marks the guard as waiting for user re-activation (boot receiver only). */
        fun setNeedsUserActivation(context: Context) {
            context.applicationContext
                .getSharedPreferences(ARMED_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_GUARD_NEEDS_ACTIVATION, true).apply()
        }

        /** Clears the re-activation flag (guard listening again, or explicit stop). */
        fun clearNeedsUserActivation(context: Context) {
            context.applicationContext
                .getSharedPreferences(ARMED_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_GUARD_NEEDS_ACTIVATION, false).apply()
        }
    }
}
