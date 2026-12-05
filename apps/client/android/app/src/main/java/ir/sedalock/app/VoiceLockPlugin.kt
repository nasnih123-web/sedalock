// SedaLock — Capacitor plugin "VoiceLock": the native implementation of the
// TypeScript contract in apps/client/src/bridge/voiceLockPlugin.ts.
//
// UNCOMPILED HERE: this VM has no Android SDK, no Java and no Kotlin compiler.
// This file has never been compiled. The first Gradle build on a machine with
// the Android SDK is the verification gate for every file in this module.
//
// Every method of VoiceLockPluginContract is implemented; nothing returns a
// faked success. Errors are rejected with Persian messages (matching the web
// fallback's wording where one exists). All long work (recording, embedding,
// network) runs on a background executor, never on the bridge thread.
//
// SEAM — verified against the Worker A / Worker B files actually on disk
// (read 2026-12-04; the original mission brief's assumed signatures differed
// in the places marked RECONCILED below — the on-disk files win):
//
//   Worker A (ir.sedalock.app.ml):
//     AudioRecorder DOES NOT EXIST (RECONCILED; also confirmed by the
//       coordinator 2026-12-04). Enrollment captures with android.media.
//       AudioRecord directly (MIC, 16 kHz mono PCM16, ~100 ms reads,
//       RMS via AudioUtils.rmsEnergy), mirroring Worker B's capture seam
//       in GuardService. AudioRecord is released in all paths.
//     AudioUtils.SAMPLE_RATE == 16000; AudioUtils.rmsEnergy(FloatArray)
//     SpeakerVerifier.get(context).extractEmbedding(samples): FloatArray
//       (192-dim, L2-normalized; RECONCILED — no SpeakerVerifier.embed)
//     VerifyPipeline.computeCentroid(embeddings): FloatArray
//       (already L2-normalized, norm 1.0)
//     VerifyPipeline.intraSpeakerStd(embeddings, centroid): Float
//       (RECONCILED — takes the centroid as a second argument)
//   Worker B (ir.sedalock.app.lock):
//     LockMode enum (DEVICE_ADMIN / ACCESSIBILITY, apiValue
//       "device_admin" / "accessibility"); LockMode.fromString fails
//       closed to DEVICE_ADMIN.
//     LockEngine.lockNow(context, mode: LockMode): LockEngine.LockResult
//       (RECONCILED — mode is a LockMode, not a String). LockEngine also
//       enforces the 30 s guard itself (returns LockResult(false,
//       "guard_active")); LockEngine.canLockNow(context) is the
//       authoritative guard check. TrustStore's lastLockAtMs is only a
//       mirror of it.
//     LockEngine.isDeviceAdminActive(context) /
//       isAccessibilityServiceEnabled(context) (RECONCILED — no local
//       duplicates in this plugin).
//     GuardService.start(context): Unit; GuardService.stop(context): Unit;
//       GuardService.isRunning: Boolean (companion property, no Context)
//       (RECONCILED — start/stop return nothing). startGuardService
//       therefore pre-validates (mic permission + local voiceprint,
//       the same fail-closed conditions GuardService checks) and then
//       reports started=true; stopGuardService reports stopped =
//       whether the guard was running before the stop.
//     AuditLogStore.log(context, event) + AuditLogStore.create(...)
//       (RECONCILED — no record()); AuditEvent is the nested
//       AuditLogStore.AuditEvent. Audit sources: "manual" for
//       user-initiated local events (this plugin), "remote_fcm" for
//       remote locks, "ambient" for the guard.
//     GuardEventBus (defined in GuardService.kt) with
//       addListener/removeListener(GuardEventListener) and
//       onAudioLevel(rms, isSpeech) / onGuardEvent(type, score,
//       transcript). NOTE: the bus can post REJECTED_SPOOF; the TS
//       GuardEventType union was extended to include it (bridge file).
//     SedaLockDeviceAdminReceiver : DeviceAdminReceiver (manifest: B)
//     LockOverlayActivity.start(context, lockTimeMs, source)
//
// Contract notes:
//   - deleteLocalVoiceprint clears LOCAL storage only. There is NO DELETE
//     /voiceprint endpoint on the server; the server copy (if synced) stays
//     until the user deletes their account / asks the server to remove it.
//   - saveServerTrustConfig is called by the TS layer after login +
//     device registration (src/lib/deviceRegistration.ts, wired from
//     OnboardingWizard). Until it runs, SedaLockMessagingService drops
//     FCM commands with REJECTED_NO_TRUST. The native registerDevice /
//     retryPendingRegistration paths are re-registration only: they need
//     a stored ServerTrust first, so they cannot bootstrap a fresh
//     install (see getDeviceIdentity below).
//   - finalizeVoiceprint ALSO syncs via ServerApi when trust is stored.
//     VoiceEnrollment.tsx additionally syncs via the TS API client; both
//     writes are idempotent server-side upserts of the same values.
//   - lockDeviceNow dryRun verifies the LOCK PATH ONLY (mode valid, the
//     admin/accessibility path active, not within the 30 s anti-flap guard)
//     and returns {locked:false, methodUsed:"dry-run"}; it never locks.
//     A real lock never sends a lock-ack from here — the ack belongs to
//     SedaLockMessagingService for remote commands only.
package ir.sedalock.app

import android.Manifest
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.result.ActivityResult
import androidx.core.content.ContextCompat
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import com.google.firebase.messaging.FirebaseMessaging
import ir.sedalock.app.fcm.CanonicalCrypto
import ir.sedalock.app.fcm.SedaLockMessagingService
import ir.sedalock.app.fcm.ServerApi
import ir.sedalock.app.fcm.TrustStore
import ir.sedalock.app.lock.AuditLogStore
import ir.sedalock.app.lock.GuardEventBus
import ir.sedalock.app.lock.GuardService
import ir.sedalock.app.lock.LockEngine
import ir.sedalock.app.lock.LockMode
import ir.sedalock.app.lock.SedaLockDeviceAdminReceiver
import ir.sedalock.app.ml.AudioUtils
import ir.sedalock.app.ml.ModelManager
import ir.sedalock.app.ml.SpeakerVerifier
import ir.sedalock.app.ml.VerifyPipeline
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import org.json.JSONObject

@CapacitorPlugin(
    name = "VoiceLock",
    permissions = [
        Permission(alias = "microphone", strings = [Manifest.permission.RECORD_AUDIO]),
        Permission(alias = "notifications", strings = [Manifest.permission.POST_NOTIFICATIONS]),
    ],
)
class VoiceLockPlugin : Plugin() {

    private val backgroundExecutor = Executors.newCachedThreadPool()

    private val guardBusListener = object : GuardEventBus.GuardEventListener {
        override fun onAudioLevel(rms: Float, isSpeech: Boolean) {
            notifyListeners(
                "onAudioLevel",
                JSObject().put("rms", rms.toDouble()).put("isSpeech", isSpeech),
            )
        }

        override fun onGuardEvent(type: String, score: Float?, transcript: String?) {
            val data = JSObject().put("type", type)
            if (score != null) data.put("score", score.toDouble())
            if (transcript != null) data.put("transcript", transcript)
            notifyListeners("onGuardEvent", data)
        }
    }

    @Volatile
    private var guardBusSubscribed = false

    @Volatile
    private var modelDownloadRunning = false

    override fun load() {
        super.load()
        // App start: a token that arrived while no JWT was stored may now
        // be registrable. Best-effort; never blocks plugin initialisation.
        backgroundExecutor.execute {
            runCatching { ServerApi.retryPendingRegistration(getContext()) }
        }
        // App start is also one of the moments a stored Lock-On-Reconnect
        // command can finally execute (connectivity may have returned).
        backgroundExecutor.execute {
            runCatching { SedaLockMessagingService.retryPendingLockCommand(getContext()) }
        }
    }

    override fun handleOnDestroy() {
        unsubscribeGuardBus()
        super.handleOnDestroy()
    }

    // -- Guard status ---------------------------------------------------------

    @PluginMethod
    fun getGuardStatus(call: PluginCall) {
        val context = getContext()
        val config = runCatching { TrustStore.getGuardConfig(context) }.getOrNull()
        // R1 §7/§8 — states the UI reads (extra keys; the TS type may
        // not name them yet, but they ride through the bridge verbatim):
        // guardNeedsUserActivation (set by the boot receiver instead of
        // auto-starting the guard), lastCommandState /
        // lastCommandFailureCause (persisted remote-lock state machine),
        // pendingLockCommand (a stored Lock-On-Reconnect command), and
        // the last FCM delivery health.
        val lastCommand = runCatching { TrustStore.getLastCommandState(context) }.getOrNull()
        val fcmHealth = runCatching { TrustStore.getFcmHealth(context) }.getOrNull()
        val result = JSObject()
            .put("isListening", GuardService.isRunning)
            .put("isDeviceAdminActive", runCatching { LockEngine.isDeviceAdminActive(context) }.getOrDefault(false))
            .put("isDeviceSecure", runCatching { LockEngine.isDeviceSecure(context) }.getOrDefault(false))
            .put("isAccessibilityActive", runCatching { LockEngine.isAccessibilityServiceEnabled(context) }.getOrDefault(false))
            .put("hasMicPermission", hasMicPermission())
            .put("hasNotificationPermission", hasNotificationPermission(context))
            .put("isBatteryUnrestricted", isBatteryUnrestricted(context))
            .put("hasLocalVoiceprint", runCatching { TrustStore.hasLocalVoiceprint(context) }.getOrDefault(false))
            .put("lockMode", config?.lockMode?.apiValue ?: TrustStore.DEFAULT_LOCK_MODE)
            .put("similarityThreshold", (config?.similarityThreshold ?: TrustStore.DEFAULT_SIMILARITY_THRESHOLD).toDouble())
            .put("customPhraseFa", config?.customPhraseFa ?: TrustStore.DEFAULT_CUSTOM_PHRASE_FA)
            .put("guardNeedsUserActivation", GuardService.needsUserActivation(context))
            .put("lastCommandState", lastCommand?.state ?: JSONObject.NULL)
            .put("lastCommandFailureCause", lastCommand?.failureCause ?: JSONObject.NULL)
            .put("pendingLockCommand", runCatching { TrustStore.getPendingLockCommand(context) }.getOrNull() != null)
            .put("fcmHealthState", fcmHealth?.state ?: JSONObject.NULL)
            .put("fcmHealthCause", fcmHealth?.cause ?: JSONObject.NULL)
        call.resolve(result)
    }

    // -- Permissions ----------------------------------------------------------

    @PluginMethod
    fun requestRequiredPermissions(call: PluginCall) {
        val context = getContext()
        val toRequest = ArrayList<String>()
        if (!hasMicPermission()) toRequest.add("microphone")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission(context)) {
            toRequest.add("notifications")
        }
        if (toRequest.isEmpty()) {
            call.resolve(permissionResult(context))
            return
        }
        // POST_NOTIFICATIONS exists only on API 33+; on older devices the
        // notifications alias is never requested (see hasNotificationPermission).
        requestPermissionForAliases(toRequest.toTypedArray(), call, "onRequiredPermissionsResult")
    }

    @PermissionCallback
    fun onRequiredPermissionsResult(call: PluginCall?) {
        // The bridge may invoke the callback with a null call if the call
        // was released; there is then nothing to resolve.
        if (call == null) return
        call.resolve(permissionResult(getContext()))
    }

    private fun permissionResult(context: Context): JSObject =
        JSObject()
            .put("mic", hasMicPermission())
            .put("notifications", hasNotificationPermission(context))

    private fun hasMicPermission(): Boolean =
        runCatching { getPermissionState("microphone") == PermissionState.GRANTED }.getOrDefault(false)

    private fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { getPermissionState("notifications") == PermissionState.GRANTED }.getOrDefault(false) ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            // Pre-33 there is no runtime notification permission; the user
            // can only have disabled notifications for the app entirely.
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.areNotificationsEnabled()
        }
    }

    // -- Device admin / system settings ---------------------------------------

    @PluginMethod
    fun requestDeviceAdmin(call: PluginCall) {
        val context = getContext()
        if (getActivity() == null) {
            call.reject("فعال‌سازی مدیر دستگاه در دسترس نیست")
            return
        }
        val component = ComponentName(context, SedaLockDeviceAdminReceiver::class.java)
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component)
            // Exact disclosure text from OnboardingWizard step 3.
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "سپر صوتی از دسترسی مدیر دستگاه صرفاً برای قفل فوری صفحه استفاده می‌کند و هیچ دسترسی به پاک‌کردن اطلاعات ندارد.",
            )
        }
        try {
            startActivityForResult(call, intent, "onDeviceAdminResult")
        } catch (e: Exception) {
            Log.e(TAG, "Could not launch device-admin prompt", e)
            call.reject("فعال‌سازی مدیر دستگاه در دسترس نیست")
        }
    }

    @ActivityCallback
    fun onDeviceAdminResult(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        // Do NOT trust the result code alone: re-query the policy manager.
        // RESULT_OK with a cancelled flow, and RESULT_CANCELED after an
        // activation, are both possible on some OEM builds.
        val active = runCatching { LockEngine.isDeviceAdminActive(getContext()) }.getOrDefault(false)
        call.resolve(JSObject().put("active", active))
    }

    @PluginMethod
    fun openAccessibilitySettings(call: PluginCall) {
        launchSettingsIntent(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), call)
    }

    @PluginMethod
    fun openBatteryOptimizationSettings(call: PluginCall) {
        // ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS opens the system list
        // without needing REQUEST_IGNORE_BATTERY_OPTIMIZATIONS (the direct
        // request intent needs that permission and is a Play-policy risk).
        launchSettingsIntent(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), call)
    }

    private fun launchSettingsIntent(intent: Intent, call: PluginCall) {
        try {
            val activity = getActivity()
            if (activity != null) {
                activity.startActivity(intent)
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                getContext().startActivity(intent)
            }
            call.resolve()
        } catch (e: Exception) {
            Log.e(TAG, "Could not launch settings intent", e)
            call.reject("باز کردن تنظیمات ممکن نشد")
        }
    }

    // -- Enrollment -----------------------------------------------------------
    //
    // Capture is done with android.media.AudioRecord directly: Worker A did
    // NOT deliver an AudioRecorder class, so there is nothing to delegate
    // to. This mirrors Worker B's capture seam in GuardService (MIC
    // source, 16 kHz mono PCM16, ~100 ms reads, RMS via
    // AudioUtils.rmsEnergy). AudioRecord is released in all paths.

    @PluginMethod
    fun recordEnrollmentSample(call: PluginCall) {
        val sampleIndex = call.getInt("sampleIndex")
            ?: return call.reject("پارامتر نامعتبر است")
        val maxDurationMs = call.getInt("maxDurationMs") ?: 6000
        if (sampleIndex < 0 || sampleIndex > 9 || maxDurationMs <= 0) {
            call.reject("پارامتر نامعتبر است")
            return
        }
        backgroundExecutor.execute {
            try {
                // Coordinator fix: nothing in the tree ever called
                // ModelManager.ensureModelsLoaded(), so on a fresh install
                // the models would never download and finalization would
                // always fail with a model-missing error. Kick the download
                // off in the background while the user records: it resumes
                // and hash-verifies, and finalizeVoiceprint() blocks on it
                // completing before embedding.
                backgroundExecutor.execute {
                    runCatching {
                        ModelManager.get(getContext()).ensureModelsLoaded { _, _ -> }
                    }
                }
                val recorded = recordSampleDirect(maxDurationMs)
                val result = JSObject()
                    .put("sampleIndex", sampleIndex)
                    .put("durationMs", recorded.durationMs)
                    .put("rmsEnergy", recorded.rmsEnergy.toDouble())
                // Same thresholds and Persian messages as the web fallback.
                if (recorded.durationMs < 1200) {
                    result.put("accepted", false)
                        .put("rejectionReasonFa", "مدت گفتار کمتر از ۱٫۲ ثانیه است")
                    call.resolve(result)
                    return@execute
                }
                if (recorded.rmsEnergy < 0.01f) {
                    result.put("accepted", false)
                        .put("rejectionReasonFa", "انرژی صدا خیلی کم است")
                    call.resolve(result)
                    return@execute
                }
                persistEnrollSample(sampleIndex, recorded.samples)
                result.put("accepted", true)
                call.resolve(result)
            } catch (e: IllegalStateException) {
                Log.e(TAG, "Enrollment recording failed", e)
                // Capture throws IllegalStateException with a Persian
                // message; surface it, falling back to the generic text.
                call.reject(e.message?.takeIf { it.isNotBlank() } ?: "ضبط صدا در دسترس نیست")
            } catch (e: Exception) {
                Log.e(TAG, "Enrollment recording failed", e)
                call.reject("ضبط صدا در دسترس نیست")
            }
        }
    }

    /**
     * Records up to [maxDurationMs] of 16 kHz mono float audio from the
     * microphone. Blocking — call off the main thread. Live RMS is
     * forwarded to onAudioLevel listeners (the enrollment sheet's level
     * meter) with the same 0.02 speech threshold GuardService uses.
     * Throws IllegalStateException with a Persian message when the
     * microphone is unavailable, busy, or permission was not granted.
     */
    private fun recordSampleDirect(maxDurationMs: Int): CapturedSample {
        require(maxDurationMs > 0) { "مدت ضبط باید مثبت باشد" }
        val sampleRate = AudioUtils.SAMPLE_RATE
        val minBufferSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferSize <= 0) {
            throw IllegalStateException("میکروفون در این دستگاه در دسترس نیست")
        }
        val chunkSamples = sampleRate / 10 // ~100 ms reads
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
            throw IllegalStateException("میکروفون در این دستگاه در دسترس نیست", e)
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("میکروفون راه‌اندازی نشد؛ شاید برنامهٔ دیگری آن را گرفته باشد")
        }
        val maxSamples = ((maxDurationMs.toLong() * sampleRate) / 1000).toInt()
        val pcm = ShortArray(chunkSamples)
        val collected = ArrayList<Float>(maxSamples)
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("ضبط صدا شروع نشد؛ میکروفون در دسترس نیست")
            }
            while (collected.size < maxSamples) {
                val toRead = minOf(chunkSamples, maxSamples - collected.size)
                val read = record.read(pcm, 0, toRead)
                if (read < 0) {
                    throw IllegalStateException("خطا در خواندن میکروفون (کد $read)")
                }
                if (read == 0) continue
                val chunk = AudioUtils.pcm16ToFloat(pcm.copyOf(read))
                val chunkRms = AudioUtils.rmsEnergy(chunk)
                // Live level meter for the enrollment sheet.
                notifyListeners(
                    "onAudioLevel",
                    JSObject().put("rms", chunkRms.toDouble()).put("isSpeech", chunkRms >= SPEECH_RMS_THRESHOLD),
                )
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
        return CapturedSample(
            samples = samples,
            durationMs = durationMs,
            rmsEnergy = AudioUtils.rmsEnergy(samples),
        )
    }

    @PluginMethod
    fun finalizeVoiceprint(call: PluginCall) {
        val customPhraseFa = call.getString("customPhraseFa")?.trim().orEmpty()
        if (customPhraseFa.isEmpty()) {
            call.reject("عبارت قفل نمی‌تواند خالی باشد")
            return
        }
        backgroundExecutor.execute {
            try {
                val samples = readEnrollSamples(getContext())
                if (samples.size < 3) {
                    call.reject("حداقل ۳ نمونهٔ صوتی لازم است؛ دوباره ثبت کنید")
                    return@execute
                }
                val context = getContext()
                // Coordinator fix: models must be present before embedding.
                // ensureModelsLoaded() downloads (resuming) anything missing
                // and verifies SHA-256; it returns false instead of
                // throwing. A failed download fails finalization with a
                // Persian message -- never a fake voiceprint.
                val modelsReady = runCatching {
                    ModelManager.get(context).ensureModelsLoaded { _, _ -> }
                }.getOrDefault(false)
                if (!modelsReady) {
                    call.reject("دانلود مدل‌های صدا کامل نشد؛ اتصال اینترنت را بررسی کنید و دوباره تلاش کنید")
                    return@execute
                }
                val verifier = SpeakerVerifier.get(context)
                val embeddings = samples.map { verifier.extractEmbedding(it) }
                // computeCentroid already returns an L2-normalized centroid
                // (norm 1.0), inside the sync API's 0.99–1.01 window.
                val centroid = VerifyPipeline.computeCentroid(embeddings)
                if (centroid.size != SpeakerVerifier.EMBEDDING_DIM) {
                    call.reject("ابعاد بردار اثر صدا نامعتبر است")
                    return@execute
                }
                val intraSpeakerStd = VerifyPipeline.intraSpeakerStd(embeddings, centroid)
                // Save locally FIRST: the local voiceprint is the primary
                // outcome of this call.
                val current = TrustStore.getGuardConfig(context)
                TrustStore.saveGuardConfig(
                    context,
                    current.lockMode.apiValue,
                    current.similarityThreshold,
                    customPhraseFa,
                )
                TrustStore.saveCentroid(context, centroid)
                // Best-effort server sync when trust is stored. A failed
                // sync does NOT fail finalisation: the TS screen
                // (VoiceEnrollment.tsx) syncs again with its own JWT, and
                // that call surfaces the real error to the user.
                val trust = runCatching { TrustStore.getServerTrust(context) }.getOrNull()
                if (trust != null) {
                    val synced = runCatching {
                        ServerApi.syncVoiceprint(
                            context,
                            ServerApi.MODEL_VERSION,
                            centroid,
                            intraSpeakerStd,
                            samples.size,
                            customPhraseFa,
                        )
                    }.getOrDefault(false)
                    if (!synced) auditLocal(context, "VOICEPRINT_SYNC_FAILED")
                }
                val embeddingArray = JSArray()
                for (value in centroid) embeddingArray.put(value.toDouble())
                val result = JSObject()
                    .put("centroidEmbedding", embeddingArray)
                    .put("intraSpeakerStd", intraSpeakerStd.toDouble())
                    .put("sampleCount", samples.size)
                    .put("modelVersion", ServerApi.MODEL_VERSION)
                call.resolve(result)
            } catch (e: Exception) {
                Log.e(TAG, "Finalize voiceprint failed", e)
                call.reject("محاسبهٔ اثر صدا انجام نشد؛ دوباره تلاش کنید")
            }
        }
    }

    @PluginMethod
    fun deleteLocalVoiceprint(call: PluginCall) {
        // LOCAL ONLY. There is no DELETE /voiceprint endpoint on the server.
        try {
            val context = getContext()
            TrustStore.clearVoiceprint(context)
            enrollDir(context).listFiles()?.forEach { it.delete() }
            call.resolve()
        } catch (e: Exception) {
            Log.e(TAG, "Delete local voiceprint failed", e)
            call.reject("حذف اثر صدای محلی انجام نشد")
        }
    }

    // -- Guard config / server trust ------------------------------------------
    //
    // BOOTSTRAP ORDER (Phase 4, Worker A): the native side cannot register
    // itself on a fresh install — ServerApi.registerDevice needs a stored
    // ServerTrust (JWT + deviceId + server key) and TrustStore.getServerTrust
    // returns null until one is saved, while saveServerTrustConfig itself
    // rejects without a deviceId and a valid server key. So the TS layer
    // owns the bootstrap: it calls getDeviceIdentity() below, registers
    // over HTTP, then saves the returned server trust. The native
    // registerDevice / retryPendingRegistration paths are RE-registration
    // only (FCM token rotation after trust exists).

    /**
     * Returns the native device identity the TS layer needs for the
     * post-login registration bootstrap: the Ed25519 public key derived
     * from the device seed (the seed itself never leaves encrypted
     * storage), the current FCM token, the Android model and the display
     * name ("SedaLock <manufacturer> <model>", same as ServerApi).
     * Rejects (Persian) when the FCM token cannot be obtained — never a
     * fake or empty token. The token fetch is asynchronous; the call is
     * resolved from the Firebase task callback.
     */
    @PluginMethod
    fun getDeviceIdentity(call: PluginCall) {
        val context = getContext()
        val publicKey = runCatching { TrustStore.getDevicePublicKeyB64(context) }.getOrNull()
        if (publicKey.isNullOrBlank()) {
            call.reject("کلید دستگاه در دسترس نیست")
            return
        }
        try {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    // Record WHY distinctly (R1 §8) instead of a bare reject.
                    val reason = when {
                        !ServerApi.isNetworkAvailable(context) ->
                            TrustStore.FAILURE_DEVICE_OFFLINE
                        else -> TrustStore.FAILURE_INVALID_FCM_TOKEN
                    }
                    runCatching { TrustStore.setFcmHealth(context, reason) }
                    call.reject("دریافت توکن اعلان انجام نشد؛ اتصال اینترنت را بررسی کنید")
                    return@addOnCompleteListener
                }
                val token = task.result
                if (token.isNullOrBlank()) {
                    call.reject("توکن اعلان در دسترس نیست")
                    return@addOnCompleteListener
                }
                val model = Build.MODEL
                val deviceName = "SedaLock ${Build.MANUFACTURER} $model".trim()
                call.resolve(
                    JSObject()
                        .put("devicePublicKeyEd25519", publicKey)
                        .put("fcmToken", token)
                        .put("androidModel", model)
                        .put("deviceName", deviceName),
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Get device identity failed", e)
            call.reject("سرویس اعلان در دسترس نیست")
        }
    }

    @PluginMethod
    fun updateGuardConfig(call: PluginCall) {
        val lockMode = call.getString("lockMode")
        val threshold = call.getFloat("similarityThreshold")
        val customPhraseFa = call.getString("customPhraseFa")?.trim().orEmpty()
        if (lockMode != "device_admin" && lockMode != "accessibility") {
            call.reject("حالت قفل نامعتبر است")
            return
        }
        // Same range the server enforces on PATCH /devices/{id}/settings.
        if (threshold == null || threshold < 0.50f || threshold > 0.85f) {
            call.reject("آستانهٔ شباهت باید بین ۰٫۵۰ و ۰٫۸۵ باشد")
            return
        }
        if (customPhraseFa.isEmpty()) {
            call.reject("عبارت قفل نمی‌تواند خالی باشد")
            return
        }
        try {
            // Local only. The TS layer owns the server PATCH
            // (patchDeviceSettings in api/client.ts, called by
            // SecuritySettings.tsx); native does not duplicate it.
            TrustStore.saveGuardConfig(getContext(), lockMode, threshold, customPhraseFa)
            call.resolve()
        } catch (e: Exception) {
            Log.e(TAG, "Update guard config failed", e)
            call.reject("ذخیرهٔ تنظیمات نگهبان انجام نشد")
        }
    }

    @PluginMethod
    fun saveServerTrustConfig(call: PluginCall) {
        val deviceId = call.getString("deviceId").orEmpty()
        val serverKey = call.getString("serverPublicKeyEd25519").orEmpty()
        val authToken = call.getString("authToken").orEmpty()
        val apiBaseUrl = call.getString("apiBaseUrl").orEmpty()
        if (deviceId.isBlank() || authToken.isBlank() || apiBaseUrl.isBlank() ||
            !CanonicalCrypto.isValidPublicKeyB64(serverKey) ||
            (!apiBaseUrl.startsWith("http://") && !apiBaseUrl.startsWith("https://"))
        ) {
            call.reject("اطلاعات اعتماد سرور نامعتبر است")
            return
        }
        try {
            TrustStore.saveServerTrust(getContext(), deviceId, serverKey, authToken, apiBaseUrl)
            // R1 §9 — key rotation: the TS layer may pass the server
            // signing kid returned by POST /devices/register (it was
            // previously dropped). Stored when present so the stored
            // trust records which server key generation it belongs to.
            // Optional: older callers omit it and nothing breaks.
            val serverSigningKid = call.getString("serverSigningKid").orEmpty()
            if (serverSigningKid.isNotBlank()) {
                TrustStore.saveServerSigningKid(getContext(), serverSigningKid)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Save server trust failed", e)
            call.reject("ذخیرهٔ اطلاعات سرور انجام نشد")
            return
        }
        // A token that arrived before login may now be registrable.
        backgroundExecutor.execute {
            runCatching { ServerApi.retryPendingRegistration(getContext()) }
        }
        call.resolve()
    }

    // -- Guard service ----------------------------------------------------------
    //
    // GuardService.start/stop return Unit (companion functions that fire
    // a service intent), so "started"/"stopped" are derived here:
    // start pre-validates the same fail-closed conditions GuardService
    // checks on entry (mic permission + local voiceprint present);
    // stop reports whether the guard was running before the stop.

    @PluginMethod
    fun startGuardService(call: PluginCall) {
        val context = getContext()
        if (!hasMicPermission()) {
            call.resolve(JSObject().put("started", false))
            return
        }
        val hasVoiceprint = runCatching { TrustStore.hasLocalVoiceprint(context) }.getOrDefault(false)
        if (!hasVoiceprint) {
            call.resolve(JSObject().put("started", false))
            return
        }
        try {
            GuardService.start(context)
            subscribeGuardBus()
            call.resolve(JSObject().put("started", true))
        } catch (e: Exception) {
            Log.e(TAG, "Start guard service failed", e)
            call.resolve(JSObject().put("started", false))
        }
    }

    @PluginMethod
    fun stopGuardService(call: PluginCall) {
        val wasRunning = GuardService.isRunning
        try {
            GuardService.stop(getContext())
            unsubscribeGuardBus()
            call.resolve(JSObject().put("stopped", wasRunning))
        } catch (e: Exception) {
            Log.e(TAG, "Stop guard service failed", e)
            call.resolve(JSObject().put("stopped", false))
        }
    }

    // -- Lock -------------------------------------------------------------------

    @PluginMethod
    fun lockDeviceNow(call: PluginCall) {
        val dryRun = call.getBoolean("dryRun") ?: false
        val modeOverride = call.getString("modeOverride")
        val context = getContext()
        val config = runCatching { TrustStore.getGuardConfig(context) }.getOrNull()
        val modeApiValue = modeOverride ?: config?.lockMode?.apiValue ?: TrustStore.DEFAULT_LOCK_MODE
        if (modeApiValue != "device_admin" && modeApiValue != "accessibility") {
            call.reject("حالت قفل نامعتبر است")
            return
        }
        val mode = LockMode.fromString(modeApiValue)
        // Authoritative 30 s guard lives in LockEngine (its own store);
        // the TrustStore value is only a mirror. The dry-run contract
        // lists this check explicitly, so it applies to dry runs too.
        if (!runCatching { LockEngine.canLockNow(context) }.getOrDefault(false)) {
            call.reject("قفل به‌تازگی انجام شده است؛ ۳۰ ثانیه صبر کنید")
            return
        }
        val pathReady = if (mode == LockMode.DEVICE_ADMIN) {
            runCatching { LockEngine.isDeviceAdminActive(context) }.getOrDefault(false)
        } else {
            runCatching { LockEngine.isAccessibilityServiceEnabled(context) }.getOrDefault(false)
        }
        if (!pathReady) {
            call.reject("مسیر قفل آماده نیست؛ مدیر دستگاه یا دسترسی‌پذیری را فعال کنید")
            return
        }
        // R1 §4 — a lock without a secure keyguard protects nothing.
        if (!runCatching { LockEngine.isDeviceSecure(context) }.getOrDefault(false)) {
            call.reject("قفل صفحه امن تنظیم نشده است. ابتدا در تنظیمات گوشی، پین، الگو یا رمز عبور تعیین کنید")
            return
        }
        if (dryRun) {
            // Verify everything WITHOUT locking. No model check: the dry
            // run covers the lock path only (SafeTestModal semantics).
            call.resolve(JSObject().put("locked", false).put("methodUsed", "dry-run"))
            return
        }
        backgroundExecutor.execute {
            try {
                val outcome = LockEngine.lockNow(context, mode)
                if (outcome.locked) {
                    // Mirror the success into TrustStore (LockEngine
                    // already recorded it in its own store).
                    runCatching { TrustStore.setLastLockAtMs(context, System.currentTimeMillis()) }
                    auditLocal(context, "LOCKED_LOCAL")
                    call.resolve(
                        JSObject()
                            .put("locked", true)
                            .put("methodUsed", outcome.methodUsed)
                            .put("state", outcome.state.name),
                    )
                } else if (outcome.state == LockEngine.LockState.LOCK_API_INVOKED) {
                    // R1 §4 — accessibility dispatch is NOT a lock.
                    // Report it honestly: dispatched, unconfirmed; the
                    // accessibility service audits LOCK_ACKED /
                    // LOCK_FAILED when performGlobalAction returns.
                    call.resolve(
                        JSObject()
                            .put("locked", false)
                            .put("methodUsed", outcome.methodUsed)
                            .put("state", outcome.state.name)
                            .put("messageFa", outcome.messageFa),
                    )
                } else {
                    // Every failure state carries its Persian message.
                    call.reject(
                        outcome.messageFa?.takeIf { it.isNotBlank() }
                            ?: "قفل دستگاه انجام نشد",
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Lock device failed", e)
                call.reject("قفل دستگاه انجام نشد")
            }
        }
    }

    // -- Audit logs ---------------------------------------------------------------

    @PluginMethod
    fun getLocalAuditLogs(call: PluginCall) {
        val limit = call.getInt("limit") ?: 30
        val safeLimit = limit.coerceIn(1, 200)
        try {
            val events = AuditLogStore.getEvents(getContext(), safeLimit)
            val array = JSArray()
            for (event in events) {
                val obj = JSObject()
                    .put("id", event.id)
                    .put("timestampMs", event.timestampMs)
                    .put("source", event.source)
                    .put("cosineScore", event.cosineScore?.toDouble() ?: JSONObject.NULL)
                    .put("phraseMatched", event.phraseMatched)
                    .put("outcome", event.outcome)
                array.put(obj)
            }
            call.resolve(JSObject().put("events", array))
        } catch (e: Exception) {
            Log.e(TAG, "Get audit logs failed", e)
            call.reject("خواندن گزارش‌های محلی انجام نشد")
        }
    }

    // -- Model downloads --------------------------------------------------------
    //
    // Issue 2: the enrollment screen used to show only the bare
    // finalizeVoiceprint() failure ("دانلود مدل‌ها کامل نشد") with no
    // per-model name, size, source or progress. These two methods expose
    // ModelManager's status/progress to the TypeScript screen, which
    // renders one row per model plus the network diagnostics box.
    // downloadModels() runs on the background executor; progress rides
    // on the "onModelDownloadProgress" listener event, and the call
    // resolves (never rejects on a failed download) with {ready} so the
    // screen can offer resume/retry. A second concurrent download call
    // is rejected while one is running.

    @PluginMethod
    fun getModelStatus(call: PluginCall) {
        try {
            val manager = ModelManager.get(getContext())
            val statuses = manager.modelStatuses()
            val models = JSArray()
            for (status in statuses) {
                models.put(
                    JSObject()
                        .put("key", status.key)
                        .put("sizeBytes", status.sizeBytes)
                        .put("downloadedBytes", status.downloadedBytes)
                        .put("state", status.state.name.lowercase())
                        .put("sourceUrl", status.sourceUrl),
                )
            }
            call.resolve(
                JSObject()
                    .put("ready", manager.isReady())
                    .put("totalBytes", ModelManager.TOTAL_DOWNLOAD_BYTES)
                    .put("downloadedBytes", statuses.sumOf { it.downloadedBytes })
                    .put("legacyBytes", manager.legacyWhisperBytes())
                    .put("models", models),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Get model status failed", e)
            call.reject("خواندن وضعیت مدل‌ها انجام نشد")
        }
    }

    @PluginMethod
    fun downloadModels(call: PluginCall) {
        if (modelDownloadRunning) {
            call.reject("دانلود مدل‌ها در حال انجام است")
            return
        }
        modelDownloadRunning = true
        backgroundExecutor.execute {
            try {
                val ready = ModelManager.get(getContext()).ensureModelsLoaded { progress ->
                    notifyListeners(
                        "onModelDownloadProgress",
                        JSObject()
                            .put("key", progress.key)
                            .put("fileDownloadedBytes", progress.fileDownloadedBytes)
                            .put("fileTotalBytes", progress.fileTotalBytes)
                            .put("overallFraction", progress.overallFraction.toDouble()),
                    )
                }
                if (ready) {
                    call.resolve(JSObject().put("ready", true))
                } else {
                    call.resolve(
                        JSObject()
                            .put("ready", false)
                            .put(
                                "errorFa",
                                "دانلود مدل‌ها کامل نشد؛ اتصال اینترنت را بررسی کنید و دوباره تلاش کنید",
                            ),
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Download models failed", e)
                call.resolve(
                    JSObject()
                        .put("ready", false)
                        .put("errorFa", "دانلود مدل‌ها انجام نشد؛ دوباره تلاش کنید"),
                )
            } finally {
                modelDownloadRunning = false
            }
        }
    }

    // -- Helpers ------------------------------------------------------------------

    @Synchronized
    private fun subscribeGuardBus() {
        if (!guardBusSubscribed) {
            GuardEventBus.addListener(guardBusListener)
            guardBusSubscribed = true
        }
    }

    @Synchronized
    private fun unsubscribeGuardBus() {
        if (guardBusSubscribed) {
            runCatching { GuardEventBus.removeListener(guardBusListener) }
            guardBusSubscribed = false
        }
    }

    private fun isBatteryUnrestricted(context: Context): Boolean {
        return try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            powerManager.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            false
        }
    }

    private fun auditLocal(context: Context, outcome: String) {
        // AuditLogStore.log never throws (it swallows write failures), so
        // this is best-effort by construction.
        AuditLogStore.log(
            context,
            AuditLogStore.create(source = "manual", outcome = outcome),
        )
    }

    private fun enrollDir(context: Context): File =
        File(context.filesDir, "enroll").apply { if (!exists()) mkdirs() }

    /** Raw float32 little-endian PCM, one file per sample index. */
    private fun persistEnrollSample(sampleIndex: Int, samples: FloatArray) {
        val file = File(enrollDir(getContext()), "sample-$sampleIndex.pcm")
        val buffer = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (value in samples) buffer.putFloat(value)
        file.outputStream().use { it.write(buffer.array()) }
    }

    private fun readEnrollSamples(context: Context): List<FloatArray> {
        val dir = enrollDir(context)
        val out = ArrayList<FloatArray>()
        for (index in 0..9) {
            val file = File(dir, "sample-$index.pcm")
            if (!file.isFile) continue
            val bytes = file.readBytes()
            if (bytes.isEmpty() || bytes.size % 4 != 0) {
                throw IllegalStateException("Corrupt enroll sample $index")
            }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val samples = FloatArray(bytes.size / 4)
            for (i in samples.indices) samples[i] = buffer.float
            out.add(samples)
        }
        return out
    }

    companion object {
        private const val TAG = "VoiceLockPlugin"
        /** RMS at/above this counts as speech for the level UI (GuardService: 0.02). */
        private const val SPEECH_RMS_THRESHOLD = 0.02f
    }
}

/** One captured enrollment sample: float mono 16 kHz samples in [-1, 1]. */
private data class CapturedSample(
    val samples: FloatArray,
    val durationMs: Long,
    val rmsEnergy: Float,
)
