// SedaLock — encrypted on-device trust store.
//
// UNCOMPILED HERE: this VM has no Android SDK, no Java and no Kotlin compiler.
// This file has never been compiled. The first Gradle build on a machine with
// the Android SDK is the verification gate for every file in this module.
//
// Storage: EncryptedSharedPreferences (androidx.security:security-crypto
// 1.1.0) backed by a MasterKey in the Android Keystore. The auth token, the
// device Ed25519 seed and the server public key are NEVER stored in plain
// SharedPreferences or in WebView localStorage on native.
//
// NOTE on deprecation: Google deprecated every API in security-crypto 1.1.0
// (July 2025) in favour of platform APIs / direct Keystore use, but ships no
// official migration and the APIs still work. This store keeps using them
// (with @Suppress("DEPRECATION")) because the Phase-3 contract mandates
// EncryptedSharedPreferences; a future migration to Keystore + Tink AEAD
// inside DataStore is a separate, user-approved task.
//
// Fail-closed: if the encrypted store cannot be created (Keystore failure),
// reads return safe defaults (no trust, no voiceprint) and writes throw
// TrustStoreException with a Persian message. Secrets are never silently
// dropped into a plaintext fallback.
package ir.sedalock.app.fcm

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import ir.sedalock.app.lock.LockMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

class TrustStoreException(message: String) : Exception(message)

/**
 * Guard config. lockMode is a [LockMode] (not a raw String): Worker B's
 * GuardService reads this config and uses `config.lockMode.apiValue` /
 * passes it to LockEngine, so a String here would not compile against
 * GuardService. The stored value is still the "device_admin" /
 * "accessibility" string; unknown stored values fail closed to
 * DEVICE_ADMIN via LockMode.fromString.
 */
data class GuardConfig(
    val lockMode: LockMode,
    val similarityThreshold: Float,
    val customPhraseFa: String,
    val centroid: FloatArray?,
)

data class ServerTrust(
    val deviceId: String,
    val serverPublicKeyEd25519: String,
    val authToken: String,
    val apiBaseUrl: String,
)

object TrustStore {
    private const val FILE_NAME = "sedalock_trust"

    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SERVER_PUBLIC_KEY = "server_public_key_ed25519"
    private const val KEY_SERVER_SIGNING_KID = "server_signing_kid"
    private const val KEY_AUTH_TOKEN = "auth_token"
    private const val KEY_API_BASE_URL = "api_base_url"
    private const val KEY_DEVICE_KEY_SEED = "device_key_seed_b64"
    private const val KEY_LOCK_MODE = "lock_mode"
    private const val KEY_SIMILARITY_THRESHOLD = "similarity_threshold"
    private const val KEY_CUSTOM_PHRASE = "custom_phrase_fa"
    private const val KEY_CENTROID_B64 = "centroid_b64"
    private const val KEY_HAS_LOCAL_VOICEPRINT = "has_local_voiceprint"
    private const val KEY_LAST_LOCK_AT_MS = "last_lock_at_ms"
    private const val KEY_SEEN_NONCES = "seen_nonces"
    private const val KEY_PENDING_FCM_TOKEN = "pending_fcm_token"
    private const val KEY_LAST_FCM_TOKEN = "last_fcm_token"

    // -- R1 §8: persisted remote-command state (TrustStore is
    // EncryptedSharedPreferences, so this survives process death and
    // reboot; the UI reads the latest record via getGuardStatus) --
    private const val KEY_COMMAND_STATES = "command_states"
    private const val MAX_COMMAND_STATES = 20

    /** A Lock-On-Reconnect command stored for execution when connectivity returns. */
    private const val KEY_PENDING_LOCK_COMMAND = "pending_lock_command"

    /** Last observed FCM delivery health (NO_GMS / NO_INTERNET / ...). */
    private const val KEY_FCM_HEALTH = "fcm_health"

    /** Command-state vocabulary (R1 §8). */
    const val COMMAND_STATE_REQUESTED = "LOCK_REQUESTED"
    const val COMMAND_STATE_API_INVOKED = "LOCK_API_INVOKED"
    const val COMMAND_STATE_UNCONFIRMED = "LOCK_STATUS_UNCONFIRMED"
    const val COMMAND_STATE_ACKED = "LOCK_ACKED"
    const val COMMAND_STATE_DELIVERY_UNKNOWN = "DELIVERY_UNKNOWN"
    const val COMMAND_STATE_EXPIRED = "COMMAND_EXPIRED"
    const val COMMAND_STATE_REJECTED = "COMMAND_REJECTED"
    const val COMMAND_STATE_FAILED = "COMMAND_FAILED"
    const val COMMAND_STATE_DEFERRED = "COMMAND_DEFERRED"

    /** Failure-cause vocabulary (R1 §8), recorded distinctly per command. */
    const val FAILURE_NO_INTERNET = "NO_INTERNET"
    const val FAILURE_NO_GMS = "NO_GMS"
    const val FAILURE_INVALID_FCM_TOKEN = "INVALID_FCM_TOKEN"
    const val FAILURE_FCM_REJECTED = "FCM_REJECTED"
    const val FAILURE_APP_FORCE_STOPPED = "APP_FORCE_STOPPED"
    const val FAILURE_DEVICE_OFFLINE = "DEVICE_OFFLINE"
    const val FAILURE_DEVICE_UNREGISTERED = "DEVICE_UNREGISTERED"
    const val FAILURE_COMMAND_EXPIRED = "COMMAND_EXPIRED"

    const val DEFAULT_LOCK_MODE = "device_admin"
    const val DEFAULT_SIMILARITY_THRESHOLD = 0.65f
    const val DEFAULT_CUSTOM_PHRASE_FA = "گوشی قفل شو"

    /** Maximum retained nonces; older entries are evicted first. */
    private const val MAX_SEEN_NONCES = 100

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    @Suppress("DEPRECATION")
    private fun prefs(context: Context): SharedPreferences {
        cachedPrefs?.let { return it }
        val appContext = context.applicationContext
        val prefs = try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            throw TrustStoreException("ذخیره‌سازی امن در دسترس نیست")
                .apply { initCause(e) }
        }
        cachedPrefs = prefs
        return prefs
    }

    // -- Guard config (called by Worker B as well; signatures are contractual) --

    fun getGuardConfig(context: Context): GuardConfig {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return GuardConfig(LockMode.DEVICE_ADMIN, DEFAULT_SIMILARITY_THRESHOLD, DEFAULT_CUSTOM_PHRASE_FA, null)
        }
        val lockMode = LockMode.fromString(p.getString(KEY_LOCK_MODE, DEFAULT_LOCK_MODE) ?: DEFAULT_LOCK_MODE)
        val threshold = p.getFloat(KEY_SIMILARITY_THRESHOLD, DEFAULT_SIMILARITY_THRESHOLD)
        val phrase = p.getString(KEY_CUSTOM_PHRASE, DEFAULT_CUSTOM_PHRASE_FA) ?: DEFAULT_CUSTOM_PHRASE_FA
        val centroid = decodeCentroid(p.getString(KEY_CENTROID_B64, null))
        return GuardConfig(lockMode, threshold, phrase, centroid)
    }

    fun saveGuardConfig(context: Context, lockMode: String, similarityThreshold: Float, customPhraseFa: String) {
        prefs(context).edit()
            .putString(KEY_LOCK_MODE, lockMode)
            .putFloat(KEY_SIMILARITY_THRESHOLD, similarityThreshold)
            .putString(KEY_CUSTOM_PHRASE, customPhraseFa)
            .apply()
    }

    /**
     * Centroid storage: base64 of the 192 floats as little-endian float32
     * bytes (192 * 4 = 768 bytes). Little-endian is documented here so the
     * reader (this file) and any future tooling agree on the byte order.
     * Extra function beyond the contractual interface; it does not change
     * any contractual signature.
     */
    fun saveCentroid(context: Context, centroid: FloatArray) {
        val buffer = ByteBuffer.allocate(centroid.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (value in centroid) buffer.putFloat(value)
        prefs(context).edit()
            .putString(KEY_CENTROID_B64, B64.encode(buffer.array()))
            .putBoolean(KEY_HAS_LOCAL_VOICEPRINT, true)
            .apply()
    }

    fun getCentroid(context: Context): FloatArray? {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return null
        }
        return decodeCentroid(p.getString(KEY_CENTROID_B64, null))
    }

    /** Clears the local voiceprint only. There is NO server DELETE endpoint. */
    fun clearVoiceprint(context: Context) {
        prefs(context).edit()
            .remove(KEY_CENTROID_B64)
            .putBoolean(KEY_HAS_LOCAL_VOICEPRINT, false)
            .apply()
    }

    fun hasLocalVoiceprint(context: Context): Boolean {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return false
        }
        return p.getBoolean(KEY_HAS_LOCAL_VOICEPRINT, false) && getCentroid(context) != null
    }

    private fun decodeCentroid(base64: String?): FloatArray? {
        if (base64.isNullOrBlank()) return null
        val bytes = B64.decodeOrNull(base64) ?: return null
        if (bytes.isEmpty() || bytes.size % 4 != 0) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(bytes.size / 4)
        for (i in out.indices) out[i] = buffer.float
        return out
    }

    // -- Server trust (deviceId / server key / JWT / API base URL) --

    fun getServerTrust(context: Context): ServerTrust? {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return null
        }
        val deviceId = p.getString(KEY_DEVICE_ID, null).orEmpty()
        val serverKey = p.getString(KEY_SERVER_PUBLIC_KEY, null).orEmpty()
        val authToken = p.getString(KEY_AUTH_TOKEN, null).orEmpty()
        val apiBaseUrl = p.getString(KEY_API_BASE_URL, null).orEmpty()
        if (deviceId.isBlank() || serverKey.isBlank() || authToken.isBlank() || apiBaseUrl.isBlank()) return null
        return ServerTrust(deviceId, serverKey, authToken, apiBaseUrl)
    }

    fun saveServerTrust(context: Context, deviceId: String, serverPublicKeyEd25519: String, authToken: String, apiBaseUrl: String) {
        prefs(context).edit()
            .putString(KEY_DEVICE_ID, deviceId)
            .putString(KEY_SERVER_PUBLIC_KEY, serverPublicKeyEd25519)
            .putString(KEY_AUTH_TOKEN, authToken)
            .putString(KEY_API_BASE_URL, apiBaseUrl)
            .apply()
    }

    /** Extra (non-contractual) helpers for the server signing key id. */
    fun saveServerSigningKid(context: Context, kid: String) {
        prefs(context).edit().putString(KEY_SERVER_SIGNING_KID, kid).apply()
    }

    fun getServerSigningKid(context: Context): String? {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return null
        }
        return p.getString(KEY_SERVER_SIGNING_KID, null)
    }

    // -- Device Ed25519 identity (generated once, never leaves the device) --

    /**
     * Returns the 32-byte device Ed25519 seed, generating and persisting it
     * (SecureRandom) on first use. The seed never leaves encrypted storage;
     * only the derived public key is ever sent to the server (registration).
     */
    fun getOrCreateDeviceKeySeed(context: Context): ByteArray {
        val p = prefs(context)
        val existing = p.getString(KEY_DEVICE_KEY_SEED, null)?.let { B64.decodeOrNull(it) }
        if (existing != null && existing.size == 32) return existing
        val seed = ByteArray(32)
        SecureRandom().nextBytes(seed)
        p.edit().putString(KEY_DEVICE_KEY_SEED, B64.encode(seed)).apply()
        return seed
    }

    /** Ed25519 public key (base64, 32 bytes raw) derived from the device seed. */
    fun getDevicePublicKeyB64(context: Context): String {
        val seed = getOrCreateDeviceKeySeed(context)
        return B64.encode(CanonicalCrypto.publicKeyFromSeed(seed))
    }

    // -- Nonce replay protection (last 100, newest first, newline-joined) --

    fun isNonceSeen(context: Context, nonce: String): Boolean {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            // Fail closed: if we cannot read the nonce store, treat the
            // nonce as already seen so no unverifiable command is honoured.
            return true
        }
        val stored = p.getString(KEY_SEEN_NONCES, null).orEmpty()
        if (stored.isEmpty()) return false
        return stored.split("\n").any { it == nonce }
    }

    fun markNonceSeen(context: Context, nonce: String) {
        val p = prefs(context)
        val stored = p.getString(KEY_SEEN_NONCES, null).orEmpty()
        val nonces = ArrayDeque<String>()
        if (stored.isNotEmpty()) {
            for (entry in stored.split("\n")) {
                if (entry.isNotEmpty() && entry != nonce) nonces.addLast(entry)
            }
        }
        nonces.addFirst(nonce)
        while (nonces.size > MAX_SEEN_NONCES) nonces.removeLast()
        p.edit().putString(KEY_SEEN_NONCES, nonces.joinToString("\n")).apply()
    }

    // -- Last lock timestamp (30 s anti-flap guard, local + remote share it) --
    // NOTE: Worker B's LockEngine is the AUTHORITATIVE guard: it enforces
    // the 30 s window itself and persists the last-lock time in its own
    // store ("sedalock_lock_guard"). This TrustStore value is a MIRROR
    // kept for the contractual interface; readers that gate a lock must
    // use LockEngine.canLockNow(context), not this value.

    fun getLastLockAtMs(context: Context): Long {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return 0L
        }
        return p.getLong(KEY_LAST_LOCK_AT_MS, 0L)
    }

    fun setLastLockAtMs(context: Context, atMs: Long) {
        prefs(context).edit().putLong(KEY_LAST_LOCK_AT_MS, atMs).apply()
    }

    // -- FCM token bookkeeping (pending registration retry) --

    fun savePendingFcmToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_PENDING_FCM_TOKEN, token).apply()
    }

    fun getPendingFcmToken(context: Context): String? {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return null
        }
        return p.getString(KEY_PENDING_FCM_TOKEN, null)
    }

    fun clearPendingFcmToken(context: Context) {
        prefs(context).edit().remove(KEY_PENDING_FCM_TOKEN).apply()
    }

    fun getLastFcmToken(context: Context): String? {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return null
        }
        return p.getString(KEY_LAST_FCM_TOKEN, null)
    }

    fun setLastFcmToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_LAST_FCM_TOKEN, token).apply()
    }

    // -- R1 §8: persisted remote-command state -------------------------
    //
    // One record per command_id: "commandId|state|failureCause|updatedAtMs",
    // newline-separated, newest first, capped at 20 records. The state
    // machine is LOCK_REQUESTED → LOCK_API_INVOKED →
    // LOCK_STATUS_UNCONFIRMED → LOCK_ACKED, with terminal states
    // DELIVERY_UNKNOWN / COMMAND_EXPIRED / COMMAND_REJECTED /
    // COMMAND_FAILED and the transient COMMAND_DEFERRED (stored
    // Lock-On-Reconnect command awaiting a retry). "Locked" is NEVER
    // reported from Firebase-accept alone: only a real lock plus a
    // server-acknowledged ack produces LOCK_ACKED.

    data class CommandStateRecord(
        val commandId: String,
        val state: String,
        val failureCause: String?,
        val updatedAtMs: Long,
    )

    fun setCommandState(context: Context, commandId: String, state: String, failureCause: String? = null) {
        if (commandId.isBlank()) return
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return
        }
        val nowMs = System.currentTimeMillis()
        val records = decodeCommandStates(p.getString(KEY_COMMAND_STATES, null))
            .filter { it.commandId != commandId }
            .toMutableList()
        records.add(0, CommandStateRecord(commandId, state, failureCause, nowMs))
        while (records.size > MAX_COMMAND_STATES) records.removeLast()
        p.edit().putString(KEY_COMMAND_STATES, encodeCommandStates(records)).apply()
    }

    fun getCommandState(context: Context, commandId: String): CommandStateRecord? {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return null
        }
        return decodeCommandStates(p.getString(KEY_COMMAND_STATES, null))
            .firstOrNull { it.commandId == commandId }
    }

    /** The most recently updated command record, if any (what the UI shows). */
    fun getLastCommandState(context: Context): CommandStateRecord? {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return null
        }
        return decodeCommandStates(p.getString(KEY_COMMAND_STATES, null)).firstOrNull()
    }

    private fun decodeCommandStates(raw: String?): List<CommandStateRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val parts = line.split("|")
            if (parts.size < 4) return@mapNotNull null
            val atMs = parts[3].toLongOrNull() ?: return@mapNotNull null
            CommandStateRecord(
                commandId = parts[0],
                state = parts[1],
                failureCause = parts[2].ifEmpty { null },
                updatedAtMs = atMs,
            )
        }
    }

    private fun encodeCommandStates(records: List<CommandStateRecord>): String =
        records.joinToString("\n") {
            "${it.commandId}|${it.state}|${it.failureCause.orEmpty()}|${it.updatedAtMs}"
        }

    // -- R1 §8: persisted Lock-On-Reconnect pending command ------------
    //
    // A validated Lock-On-Reconnect command whose first execution
    // attempt failed transiently is stored here (whole signed message)
    // and retried when connectivity returns (app start, boot, or the
    // next FCM delivery). The record survives process death AND reboot
    // (EncryptedSharedPreferences). The signed expiry (expires_at_ms)
    // is still a hard deadline: a stored command is never executed
    // past it. The nonce is marked seen ONLY when the lock actually
    // executes, so a re-delivered duplicate overwrites the same
    // pending record instead of being mistaken for a replay.

    data class PendingLockCommand(
        val commandId: String,
        val deviceId: String,
        val issuedAtMs: Long,
        val expiresAtMs: Long,
        val nonce: String,
        val lockMode: String,
        val signatureEd25519: String,
        val receivedAtMs: Long,
    )

    fun savePendingLockCommand(context: Context, command: PendingLockCommand) {
        val json = org.json.JSONObject()
            .put("command_id", command.commandId)
            .put("device_id", command.deviceId)
            .put("issued_at_ms", command.issuedAtMs)
            .put("expires_at_ms", command.expiresAtMs)
            .put("nonce", command.nonce)
            .put("lock_mode", command.lockMode)
            .put("signature_ed25519", command.signatureEd25519)
            .put("received_at_ms", command.receivedAtMs)
        prefs(context).edit().putString(KEY_PENDING_LOCK_COMMAND, json.toString()).apply()
    }

    fun getPendingLockCommand(context: Context): PendingLockCommand? {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return null
        }
        val raw = p.getString(KEY_PENDING_LOCK_COMMAND, null) ?: return null
        return try {
            val json = org.json.JSONObject(raw)
            PendingLockCommand(
                commandId = json.optString("command_id", ""),
                deviceId = json.optString("device_id", ""),
                issuedAtMs = json.optLong("issued_at_ms", 0L),
                expiresAtMs = json.optLong("expires_at_ms", 0L),
                nonce = json.optString("nonce", ""),
                lockMode = json.optString("lock_mode", ""),
                signatureEd25519 = json.optString("signature_ed25519", ""),
                receivedAtMs = json.optLong("received_at_ms", 0L),
            ).takeIf {
                it.commandId.isNotBlank() && it.nonce.isNotBlank() &&
                    it.expiresAtMs > 0L && it.signatureEd25519.isNotBlank()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun clearPendingLockCommand(context: Context) {
        try {
            prefs(context).edit().remove(KEY_PENDING_LOCK_COMMAND).apply()
        } catch (_: TrustStoreException) {
            // Best-effort: a corrupt store already fails closed elsewhere.
        }
    }

    // -- R1 §8: FCM delivery health -------------------------------------
    //
    // Last observed FCM-side failure (NO_GMS / DEVICE_OFFLINE /
    // INVALID_FCM_TOKEN / NO_INTERNET), "state|cause|atMs". Recorded by
    // onBoot / onNewToken / getDeviceIdentity when the token cannot be
    // obtained. APP_FORCE_STOPPED and FCM_REJECTED are defined in the
    // vocabulary but NOT observable from inside the app: after a
    // force-stop FCM stops delivering entirely (the absence of delivery
    // is visible only server-side), and an FCM send rejection is a
    // server-side event — both are recorded here only if a future
    // server field reports them; they are never fabricated locally.

    data class FcmHealth(val state: String, val cause: String?, val updatedAtMs: Long)

    fun setFcmHealth(context: Context, state: String, cause: String? = null) {
        try {
            prefs(context).edit()
                .putString(KEY_FCM_HEALTH, "$state|${cause.orEmpty()}|${System.currentTimeMillis()}")
                .apply()
        } catch (_: TrustStoreException) {
            // Best-effort only.
        }
    }

    fun getFcmHealth(context: Context): FcmHealth? {
        val p = try {
            prefs(context)
        } catch (_: TrustStoreException) {
            return null
        }
        val raw = p.getString(KEY_FCM_HEALTH, null) ?: return null
        val parts = raw.split("|")
        if (parts.size < 3) return null
        return FcmHealth(
            state = parts[0],
            cause = parts[1].ifEmpty { null },
            updatedAtMs = parts[2].toLongOrNull() ?: return null,
        )
    }
}
