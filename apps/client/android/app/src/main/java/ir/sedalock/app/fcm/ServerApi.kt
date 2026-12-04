// SedaLock — minimal HTTPS client for device registration, lock-ack and
// voiceprint sync. HttpURLConnection only; no new dependency.
//
// UNCOMPILED HERE: this VM has no Android SDK, no Java and no Kotlin compiler.
// This file has never been compiled. The first Gradle build on a machine with
// the Android SDK is the verification gate for every file in this module.
//
// Endpoints (verified against apps/backend/app/api/devices.py and
// apps/backend/app/api/voiceprint.py; all routes live under /api/v1):
//   POST /devices/register            JWT auth. Body: device_name,
//     android_model, fcm_token, device_public_key_ed25519 (base64).
//     Response: device_id, server_public_key_ed25519, server_signing_kid.
//     Re-registering with the same fcm_token updates the record.
//   POST /devices/{id}/lock-ack      NO JWT (device-signature auth).
//     Body: command_id, locked_at_epoch_ms, lock_method_used,
//     signature_ed25519 (base64 Ed25519 over the canonical string of
//     {command_id, device_id, locked_at_epoch_ms, lock_method_used},
//     signed with the DEVICE key). True only on HTTP 200 with
//     outcome == "LOCK_ACKED".
//   POST /voiceprint/sync             JWT auth. Body: model_version,
//     centroid_embedding (exactly 192 floats, L2 norm 0.99–1.01),
//     intra_speaker_std, sample_count (3–10), custom_local_phrase_fa.
//     True only on HTTP 200.
//
// Timeouts: connect 10 s, read 30 s. All functions are blocking and MUST be
// called off the main thread (@WorkerThread). Errors become Persian-message
// exceptions (ServerApiException) or false — tokens and raw server bodies
// are never included in messages or logs.
package ir.sedalock.app.fcm

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.annotation.WorkerThread
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

class ServerApiException(
    message: String,
    /** HTTP status of a failed response, null for a transport failure. */
    val httpStatus: Int? = null,
    /** True when the request never completed (no route / no network). */
    val ioFailure: Boolean = false,
) : Exception(message)

/** Typed result of a lock-ack attempt (R1 §8). */
sealed class AckResult {
    /** Server answered HTTP 200 with outcome == "LOCK_ACKED". */
    object Acked : AckResult()

    /** The ack was not accepted. [reason] is one of the R1 failure states. */
    data class Failed(val reason: String, val httpStatus: Int? = null) : AckResult()
}

data class RegisterResult(
    val deviceId: String,
    val serverPublicKeyEd25519: String,
    val serverSigningKid: String,
)

object ServerApi {
    const val MODEL_VERSION = "3dspeaker_campplus_zh_en_16k_v1"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000

    /**
     * Register (or re-register) this device. Requires a saved ServerTrust
     * (JWT + API base URL — supplied by the TS layer via
     * saveServerTrustConfig). On success the trust store is updated with
     * the returned device id / server key / signing kid, and the FCM token
     * bookkeeping is updated. Throws ServerApiException (Persian) on any
     * failure; never returns a partial result.
     */
    @WorkerThread
    fun registerDevice(context: Context, fcmToken: String): RegisterResult {
        val trust = TrustStore.getServerTrust(context)
            ?: throw ServerApiException("اطلاعات سرور ذخیره نشده است؛ ابتدا وارد شوید")
        if (fcmToken.isBlank()) throw ServerApiException("توکن اعلان نامعتبر است")
        val body = JSONObject()
            .put("device_name", "SedaLock ${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("android_model", Build.MODEL)
            .put("fcm_token", fcmToken)
            .put("device_public_key_ed25519", TrustStore.getDevicePublicKeyB64(context))
        val response = postJson(trust.apiBaseUrl, "/devices/register", body, trust.authToken)
        val deviceId = response.optString("device_id", "")
        val serverKey = response.optString("server_public_key_ed25519", "")
        val kid = response.optString("server_signing_kid", "")
        if (deviceId.isBlank() || serverKey.isBlank()) {
            throw ServerApiException("پاسخ ثبت دستگاه نامعتبر است")
        }
        if (!CanonicalCrypto.isValidPublicKeyB64(serverKey)) {
            throw ServerApiException("کلید عمومی سرور نامعتبر است")
        }
        TrustStore.saveServerTrust(context, deviceId, serverKey, trust.authToken, trust.apiBaseUrl)
        if (kid.isNotBlank()) TrustStore.saveServerSigningKid(context, kid)
        TrustStore.setLastFcmToken(context, fcmToken)
        if (TrustStore.getPendingFcmToken(context) == fcmToken) {
            TrustStore.clearPendingFcmToken(context)
        }
        return RegisterResult(deviceId, serverKey, kid)
    }

    /**
     * Send the lock acknowledgement for a remote lock command. Device-
     * signature auth only — no JWT is sent. Returns [AckResult.Acked]
     * only on HTTP 200 with outcome == "LOCK_ACKED". Any failure
     * (network, 401 INVALID_DEVICE_SIGNATURE, 404, …) returns
     * [AckResult.Failed] with a distinct reason (R1 §8): a transport
     * failure while offline is DEVICE_OFFLINE, a transport failure
     * with apparent connectivity is NO_INTERNET, HTTP 404 is
     * DEVICE_UNREGISTERED (the server has no device / no matching
     * LOCK_DISPATCHED event for this command), 401 is a signature
     * rejection, 429/5xx is a server error. The caller decides about a
     * single retry. Never throws for a server-side rejection.
     *
     * The HTTP contract is unchanged: same path, same signed body
     * {command_id, locked_at_epoch_ms, lock_method_used,
     * signature_ed25519} over the canonical string of {command_id,
     * device_id, locked_at_epoch_ms, lock_method_used} with the DEVICE
     * key — verified against apps/backend/app/api/devices.py lock_ack.
     */
    @WorkerThread
    fun sendLockAckDetailed(context: Context, commandId: String, lockedAtMs: Long, lockMethodUsed: String): AckResult {
        return try {
            val trust = TrustStore.getServerTrust(context)
                ?: return AckResult.Failed(TrustStore.FAILURE_DEVICE_UNREGISTERED)
            val deviceId = trust.deviceId
            val fields = mapOf(
                "command_id" to commandId,
                "device_id" to deviceId,
                "locked_at_epoch_ms" to lockedAtMs.toString(),
                "lock_method_used" to lockMethodUsed,
            )
            val seed = TrustStore.getOrCreateDeviceKeySeed(context)
            val signature = CanonicalCrypto.signEd25519(fields, seed)
            val body = JSONObject()
                .put("command_id", commandId)
                .put("locked_at_epoch_ms", lockedAtMs)
                .put("lock_method_used", lockMethodUsed)
                .put("signature_ed25519", signature)
            val path = "/devices/${URLEncoder.encode(deviceId, "UTF-8")}/lock-ack"
            val response = postJson(trust.apiBaseUrl, path, body, authToken = null)
            if (response.optString("outcome", "") == "LOCK_ACKED") {
                AckResult.Acked
            } else {
                // HTTP 200 but the server did not record LOCK_ACKED
                // (e.g. no matching LOCK_DISPATCHED event): a definitive
                // ack rejection, not a network failure.
                AckResult.Failed("LOCK_ACK_FAILED")
            }
        } catch (e: ServerApiException) {
            when {
                e.ioFailure -> AckResult.Failed(
                    if (isNetworkAvailable(context)) TrustStore.FAILURE_NO_INTERNET
                    else TrustStore.FAILURE_DEVICE_OFFLINE,
                )
                e.httpStatus == 404 -> AckResult.Failed(
                    TrustStore.FAILURE_DEVICE_UNREGISTERED,
                    httpStatus = 404,
                )
                e.httpStatus == 401 -> AckResult.Failed(
                    TrustStore.FAILURE_FCM_REJECTED,
                    httpStatus = 401,
                )
                else -> AckResult.Failed(
                    TrustStore.FAILURE_NO_INTERNET,
                    httpStatus = e.httpStatus,
                )
            }
        } catch (_: Exception) {
            AckResult.Failed(TrustStore.FAILURE_NO_INTERNET)
        }
    }

    /**
     * Send the lock acknowledgement for a remote lock command. Device-
     * signature auth only — no JWT is sent. Returns true only on HTTP 200
     * with outcome == "LOCK_ACKED". Any failure (network, 401
     * INVALID_DEVICE_SIGNATURE, 404, …) returns false; the caller decides
     * about a single retry. Never throws for a server-side rejection.
     */
    @WorkerThread
    fun sendLockAck(context: Context, commandId: String, lockedAtMs: Long, lockMethodUsed: String): Boolean {
        return sendLockAckDetailed(context, commandId, lockedAtMs, lockMethodUsed) is AckResult.Acked
    }

    /**
     * True when an active network is connected. Used to tell
     * DEVICE_OFFLINE (no network at all) apart from NO_INTERNET (a
     * request failed despite apparent connectivity).
     */
    fun isNetworkAvailable(context: Context): Boolean {
        return try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            val network = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Sync the local voiceprint centroid to the server. Requires saved
     * ServerTrust (JWT). Returns true only on HTTP 200. The centroid is
     * validated locally first (exactly 192 values, L2 norm 0.99–1.01);
     * a validation failure throws ServerApiException (Persian) because it
     * means the local voiceprint itself is unusable, not a network issue.
     */
    @WorkerThread
    fun syncVoiceprint(
        context: Context,
        modelVersion: String,
        centroid: FloatArray,
        intraSpeakerStd: Float,
        sampleCount: Int,
        customPhraseFa: String,
    ): Boolean {
        if (centroid.size != 192) {
            throw ServerApiException("ابعاد بردار اثر صدا نامعتبر است")
        }
        var normSq = 0.0
        for (value in centroid) normSq += value.toDouble() * value.toDouble()
        val norm = kotlin.math.sqrt(normSq)
        if (norm < 0.99 || norm > 1.01) {
            throw ServerApiException("نرم بردار اثر صدا خارج از بازهٔ مجاز است")
        }
        if (sampleCount < 3 || sampleCount > 10) {
            throw ServerApiException("تعداد نمونه‌های صوتی نامعتبر است")
        }
        val trust = TrustStore.getServerTrust(context)
            ?: throw ServerApiException("اطلاعات سرور ذخیره نشده است؛ ابتدا وارد شوید")
        val embedding = JSONArray()
        for (value in centroid) embedding.put(value.toDouble())
        val body = JSONObject()
            .put("model_version", modelVersion)
            .put("centroid_embedding", embedding)
            .put("intra_speaker_std", intraSpeakerStd.toDouble())
            .put("sample_count", sampleCount)
            .put("custom_local_phrase_fa", customPhraseFa)
        return try {
            postJson(trust.apiBaseUrl, "/voiceprint/sync", body, trust.authToken)
            true
        } catch (_: ServerApiException) {
            false
        }
    }

    /**
     * Best-effort retry of a pending FCM-token registration (token arrived
     * via onNewToken while no JWT was stored yet). Called on app start
     * (VoiceLockPlugin.load) and from SedaLockMessagingService.onBoot.
     * Never throws.
     */
    @WorkerThread
    fun retryPendingRegistration(context: Context) {
        try {
            val pending = TrustStore.getPendingFcmToken(context) ?: return
            if (TrustStore.getServerTrust(context) == null) return
            if (pending == TrustStore.getLastFcmToken(context)) {
                TrustStore.clearPendingFcmToken(context)
                return
            }
            registerDevice(context, pending)
        } catch (_: Exception) {
            // Stay pending; the next app start retries. Never crash the caller.
        }
    }

    // -- HTTP plumbing -------------------------------------------------------

    /**
     * POST a JSON object; returns the parsed JSON response on HTTP 2xx.
     * Throws ServerApiException with a Persian, token-free message otherwise.
     * The apiBaseUrl must be http(s); anything else is rejected before any
     * network use. http:// is accepted deliberately: the TS default
     * apiBaseUrl is http://localhost:8000 for local development.
     */
    @WorkerThread
    private fun postJson(apiBaseUrl: String, path: String, body: JSONObject, authToken: String?): JSONObject {
        val base = apiBaseUrl.trimEnd('/')
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            throw ServerApiException("نشانی سرور نامعتبر است")
        }
        val url = try {
            URL("$base/api/v1$path")
        } catch (_: Exception) {
            throw ServerApiException("نشانی سرور نامعتبر است")
        }
        var connection: HttpURLConnection? = null
        try {
            connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            if (authToken != null) {
                connection.setRequestProperty("Authorization", "Bearer $authToken")
            }
            connection.outputStream.use { out ->
                out.write(body.toString().toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                // Drain the error stream so the connection can be reused;
                // its content is never surfaced (it may contain internals).
                try {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } catch (_: Exception) {
                }
                throw ServerApiException(persianMessageForStatus(status), httpStatus = status)
            }
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return try {
                JSONObject(text)
            } catch (_: Exception) {
                throw ServerApiException("پاسخ سرور نامعتبر است")
            }
        } catch (e: ServerApiException) {
            throw e
        } catch (_: IOException) {
            throw ServerApiException("خطا در ارتباط با سرور", ioFailure = true)
        } finally {
            connection?.disconnect()
        }
    }

    private fun persianMessageForStatus(status: Int): String =
        when (status) {
            401 -> "توکن ورود منقضی شده است؛ دوباره وارد شوید"
            403 -> "دسترسی به این عملیات مجاز نیست"
            404 -> "دستگاه یا سرویس یافت نشد"
            422 -> "داده‌های ارسالی نامعتبر است"
            429 -> "درخواست‌ها بیش از حد مجاز است؛ کمی بعد تلاش کنید"
            in 500..599 -> "خطای سرور"
            else -> "خطا در ارتباط با سرور"
        }
}
