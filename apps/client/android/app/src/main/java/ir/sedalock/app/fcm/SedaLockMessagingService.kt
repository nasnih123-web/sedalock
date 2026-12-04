// SedaLock — Firebase Cloud Messaging receiver for signed remote-lock commands.
//
// UNCOMPILED HERE: this VM has no Android SDK, no Java and no Kotlin compiler.
// This file has never been compiled. The first Gradle build on a machine with
// the Android SDK is the verification gate for every file in this module.
//
// Server contract (verified against apps/backend/app/services/fcm.py):
// data-only FCM message, Android high priority, TTL 60 s. Data fields (ALL
// strings): action="LOCK_DEVICE_NOW", command_id, device_id, issued_at_ms,
// expires_at_ms (= issued_at_ms + 90000), nonce, lock_mode
// ("device_admin" | "accessibility"), signature_ed25519 (base64 Ed25519 over
// the canonical string of the other 7 fields, signed with the SERVER key).
//
// HMAC CONTRACT FACT (verified by grep over apps/backend/app/): the server
// sends NO HMAC in the FCM message — only the Ed25519 signature. This service
// therefore checks Ed25519 + TTL + action + device_id + nonce-freshness ONLY.
// Do NOT invent an HMAC check.
//
// R1 §8 — COMMAND-STATE SEPARATION. A remote lock is a state machine,
// persisted in TrustStore (survives restart) and mirrored in the audit log:
//   LOCK_REQUESTED → LOCK_API_INVOKED → LOCK_STATUS_UNCONFIRMED (accessibility
//   dispatch only) → LOCK_ACKED
// Terminal states: DELIVERY_UNKNOWN (the ack may or may not have reached the
// server — network failed mid-ack), COMMAND_EXPIRED (past expires_at_ms),
// COMMAND_REJECTED (failed validation: bad signature / nonce replay / wrong
// device / bad mode / missing field / no trust), COMMAND_FAILED (the lock
// itself or a definitive ack rejection failed).
// "Locked" is NEVER shown from Firebase-accept alone: only a real lock plus
// a server-acknowledged ack produces LOCK_ACKED.
//
// R1 §8 — EXPIRY POLICIES (from the message field `lock_policy`):
//   - Immediate (default): the command expires at expires_at_ms. Past it,
//     the command is dropped with COMMAND_EXPIRED and never executed.
//   - Lock-On-Reconnect ("lock_on_reconnect"): a validated command whose
//     first execution attempt fails transiently is stored persistently
//     (TrustStore pending command) and executed when connectivity returns
//     (app start, boot, or the next FCM delivery). The signed expiry is
//     STILL a hard deadline — a stored command is never executed past
//     expires_at_ms.
//   The backend (fcm.py, verified 2026-12-04) sends NO lock_policy field
//   today, so every current command is Immediate by default. NOTE: the
//   policy field is NOT part of the signed canonical set — it is trusted
//   only via the FCM transport channel. Before the server starts sending
//   it, it MUST be added to the signed canonical fields in fcm.py (and
//   to the verified `fields` map below); until then a Lock-On-Reconnect
//   value is honoured as transport-trusted only.
//
// Verification order (fail closed; a rejection locks nothing and shows the
// user nothing — it only writes an audit event + a COMMAND_REJECTED state):
//   (a) action == "LOCK_DEVICE_NOW", else drop;
//   (b) device_id == stored deviceId, else drop;
//   (c) Ed25519 verify over the 7 fields with the stored server public key,
//       else drop + audit REJECTED_BAD_SIGNATURE;
//   (d) TTL via CanonicalCrypto.isCommandFresh (window <= 90000 ms,
//       5 s skew on issued_at_ms), else drop;
//   (e) nonce not seen before, else drop (replay);
//   (f) on success: mark nonce seen BEFORE locking for Immediate commands
//       (a command is single-use even if the lock itself then fails). For
//       Lock-On-Reconnect commands the nonce is marked seen only when the
//       lock actually executes, so a deferred command can still be
//       retried and a re-delivered duplicate overwrites the same pending
//       record instead of looking like a replay.
//   (g) lock via LockEngine (Worker B), record the audit event, show
//       LockOverlayActivity, and send the lock-ack via ServerApi (one
//       retry after 5 s, then give up — never retry forever).
//
// If no server trust is stored (saveServerTrustConfig was never called),
// commands are dropped with a REJECTED_NO_TRUST audit event. The device
// NEVER locks without a verified signature.
//
// onMessageReceived runs on Firebase's worker thread (not the main thread),
// so the lock itself happens synchronously here; the ack runs on a dedicated
// background executor so a slow ack cannot stall FCM delivery.
//
// LockAckDedupe is DELIBERATELY NOT wired here (R1 owner decision,
// pending): the ack path is single-shot per delivery plus one retry, and
// a replayed command is dropped by the nonce store. A legitimately
// re-sent command with a new nonce and the same command_id is not
// deduped at the ack layer. Do not wire it without the owner decision.
package ir.sedalock.app.fcm

import android.content.Context
import android.util.Log
import com.google.android.gms.common.GoogleApiAvailability
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import ir.sedalock.app.lock.AuditLogStore
import ir.sedalock.app.lock.LockEngine
import ir.sedalock.app.lock.LockMode
import ir.sedalock.app.lock.LockOverlayActivity
import java.util.concurrent.Executors

class SedaLockMessagingService : FirebaseMessagingService() {

    private val ackExecutor = Executors.newSingleThreadExecutor()

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val context = applicationContext
        val data = remoteMessage.data
        // Data-only handling: a message with no data payload is not a command.
        // A notification payload, if one ever arrived alongside data, is
        // ignored — the server never sends one (see fcm.py).
        if (data.isEmpty()) return
        // A reconnect that delivered this message may also be the moment a
        // stored Lock-On-Reconnect command can finally execute.
        runCatching { retryPendingLockCommand(context) }
        val commandId = data["command_id"].orEmpty()
        val nowMs = System.currentTimeMillis()
        val policy = parseLockPolicy(data["lock_policy"])

        val action = data["action"]
        if (action != ACTION_LOCK_DEVICE_NOW) {
            reject(context, commandId, "REJECTED_BAD_ACTION")
            return
        }
        val trust = try {
            TrustStore.getServerTrust(context)
        } catch (_: Exception) {
            null
        }
        if (trust == null) {
            // No server key / device id on file: nothing can be verified.
            reject(context, commandId, "REJECTED_NO_TRUST")
            return
        }
        val deviceId = data["device_id"]
        if (deviceId.isNullOrBlank() || deviceId != trust.deviceId) {
            reject(context, commandId, "REJECTED_DEVICE_MISMATCH")
            return
        }
        val lockMode = data["lock_mode"]
        if (lockMode != "device_admin" && lockMode != "accessibility") {
            reject(context, commandId, "REJECTED_BAD_MODE")
            return
        }
        // All 7 signed fields must be present and non-blank.
        val fields = mapOf(
            "action" to action,
            "command_id" to (data["command_id"] ?: ""),
            "device_id" to deviceId,
            "issued_at_ms" to (data["issued_at_ms"] ?: ""),
            "expires_at_ms" to (data["expires_at_ms"] ?: ""),
            "nonce" to (data["nonce"] ?: ""),
            "lock_mode" to lockMode,
        )
        if (fields.values.any { it.isBlank() }) {
            reject(context, commandId, "REJECTED_MISSING_FIELD")
            return
        }
        val signature = data["signature_ed25519"]
        if (signature.isNullOrBlank() ||
            !CanonicalCrypto.verifyEd25519(fields, signature, trust.serverPublicKeyEd25519)
        ) {
            reject(context, commandId, "REJECTED_BAD_SIGNATURE")
            return
        }
        val issuedAtMs = data["issued_at_ms"]!!.toLongOrNull()
        val expiresAtMs = data["expires_at_ms"]!!.toLongOrNull()
        if (issuedAtMs == null || expiresAtMs == null) {
            reject(context, commandId, "REJECTED_BAD_TIMESTAMP")
            return
        }
        if (!CanonicalCrypto.isCommandFresh(issuedAtMs, expiresAtMs, nowMs)) {
            if (nowMs < issuedAtMs - 5_000) {
                reject(context, commandId, "REJECTED_NOT_YET_VALID")
            } else {
                // Expired: recorded distinctly as COMMAND_EXPIRED, never executed.
                audit(context, "COMMAND_EXPIRED")
                TrustStore.setCommandState(
                    context,
                    commandId,
                    TrustStore.COMMAND_STATE_EXPIRED,
                    TrustStore.FAILURE_COMMAND_EXPIRED,
                )
            }
            return
        }
        val nonce = data["nonce"]!!
        if (TrustStore.isNonceSeen(context, nonce)) {
            // Replay: dropped with COMMAND_REJECTED + audit. The nonce
            // store is consulted BEFORE any locking, always.
            reject(context, commandId, "REJECTED_NONCE_REPLAY")
            return
        }
        if (policy == LockPolicy.IMMEDIATE) {
            // Mark the nonce seen BEFORE locking: a command is single-use
            // even if the lock itself then fails.
            try {
                TrustStore.markNonceSeen(context, nonce)
            } catch (_: Exception) {
                reject(context, commandId, "REJECTED_NONCE_STORE")
                return
            }
        }

        // Validated and accepted: the command is now LOCK_REQUESTED.
        TrustStore.setCommandState(context, commandId, TrustStore.COMMAND_STATE_REQUESTED)
        audit(context, "LOCK_REQUESTED")
        executeLockCommand(
            context = context,
            commandId = commandId,
            lockMode = LockMode.fromString(lockMode),
            nonce = nonce,
            issuedAtMs = issuedAtMs,
            expiresAtMs = expiresAtMs,
            signature = signature!!,
            deviceId = deviceId,
            policy = policy,
            nowMs = nowMs,
        )
    }

    /**
     * Executes one validated lock command (fresh delivery or a stored
     * Lock-On-Reconnect retry). Returns nothing; every outcome is
     * recorded as a command state + an audit row.
     */
    private fun executeLockCommand(
        context: Context,
        commandId: String,
        lockMode: LockMode,
        nonce: String,
        issuedAtMs: Long,
        expiresAtMs: Long,
        signature: String,
        deviceId: String,
        policy: LockPolicy,
        nowMs: Long,
    ) {
        val lockedAtMs = System.currentTimeMillis()
        val lockResult: LockEngine.LockResult
        try {
            lockResult = LockEngine.lockNow(
                context,
                lockMode,
                LockEngine.PendingAck(commandId, lockedAtMs),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Remote lock failed", e)
            failCommand(context, commandId, nonce, "LOCK_FAILED")
            return
        }
        when {
            lockResult.locked -> {
                // Device-admin path: the platform lock API ran. This is
                // LOCK_API_INVOKED — not "locked" yet. The ack decides.
                TrustStore.setCommandState(
                    context,
                    commandId,
                    TrustStore.COMMAND_STATE_API_INVOKED,
                )
                audit(context, "LOCK_API_INVOKED")
                markNonceSeenBestEffort(context, nonce)
                try {
                    TrustStore.setLastLockAtMs(context, lockedAtMs)
                } catch (_: Exception) {
                    // Non-fatal: LockEngine recorded it in its own store.
                }
                try {
                    LockOverlayActivity.start(context, lockedAtMs, "remote_fcm")
                } catch (e: Exception) {
                    Log.e(TAG, "Could not show lock overlay", e)
                }
                // Ack is best-effort and asynchronous: one retry after
                // 5 s, then give up (audited). It must never block FCM
                // delivery or retry forever.
                ackExecutor.execute {
                    sendAckAndRecordState(
                        context,
                        commandId,
                        lockedAtMs,
                        lockResult.methodUsed,
                    )
                }
            }
            lockResult.state == LockEngine.LockState.LOCK_API_INVOKED -> {
                // Accessibility dispatch: the lock is NOT confirmed.
                // The accessibility service resolves this to LOCK_ACKED /
                // LOCK_FAILED (and sends the ack) once
                // performGlobalAction returns. Nothing here may claim
                // success or send an ack for a lock that may not happen.
                TrustStore.setCommandState(
                    context,
                    commandId,
                    TrustStore.COMMAND_STATE_UNCONFIRMED,
                )
                audit(context, "LOCK_STATUS_UNCONFIRMED")
                markNonceSeenBestEffort(context, nonce)
            }
            lockResult.state == LockEngine.LockState.GUARD_ACTIVE &&
                policy == LockPolicy.LOCK_ON_RECONNECT -> {
                // Transient suppression: store for execution when
                // connectivity returns (the 30 s window will have
                // passed by then). The nonce stays unmarked so the
                // stored command is still executable.
                TrustStore.savePendingLockCommand(
                    context,
                    TrustStore.PendingLockCommand(
                        commandId = commandId,
                        deviceId = deviceId,
                        issuedAtMs = issuedAtMs,
                        expiresAtMs = expiresAtMs,
                        nonce = nonce,
                        lockMode = lockMode.apiValue,
                        signatureEd25519 = signature,
                        receivedAtMs = nowMs,
                    ),
                )
                TrustStore.setCommandState(
                    context,
                    commandId,
                    TrustStore.COMMAND_STATE_DEFERRED,
                    "GUARD_ACTIVE",
                )
                audit(context, "COMMAND_DEFERRED")
            }
            else -> {
                // Terminal lock failure (ADMIN_NOT_ACTIVE /
                // DEVICE_NOT_SECURE / LOCK_PERMISSION_DENIED / ...).
                // A Lock-On-Reconnect command is NOT stored for these:
                // retrying cannot fix a missing grant or keyguard.
                failCommand(context, commandId, nonce, lockResult.state.name)
            }
        }
    }

    /** Records a terminal lock failure (audit + command state). */
    private fun failCommand(
        context: Context,
        commandId: String,
        nonce: String,
        cause: String,
    ) {
        audit(context, "LOCK_FAILED")
        TrustStore.setCommandState(
            context,
            commandId,
            TrustStore.COMMAND_STATE_FAILED,
            cause,
        )
        // A failed command is single-use: mark its nonce so a replayed
        // copy cannot re-run the same failure (or a later retry) loop.
        // For a deferred Lock-On-Reconnect command this is NOT called —
        // see executeLockCommand.
        markNonceSeenBestEffort(context, nonce)
    }

    private fun markNonceSeenBestEffort(context: Context, nonce: String) {
        runCatching { TrustStore.markNonceSeen(context, nonce) }
    }

    /** Rejects a command: audit with the specific reason + COMMAND_REJECTED state. */
    private fun reject(context: Context, commandId: String, reason: String) {
        audit(context, reason)
        TrustStore.setCommandState(
            context,
            commandId,
            TrustStore.COMMAND_STATE_REJECTED,
            reason,
        )
    }

    override fun onNewToken(token: String) {
        val context = applicationContext
        if (token.isBlank()) {
            // A blank token is not a token: record it distinctly instead
            // of storing an empty pending token that can never register.
            TrustStore.setFcmHealth(context, TrustStore.FAILURE_INVALID_FCM_TOKEN)
            audit(context, "INVALID_FCM_TOKEN")
            return
        }
        try {
            TrustStore.savePendingFcmToken(context, token)
        } catch (_: Exception) {
            return
        }
        ackExecutor.execute {
            // Needs the JWT: if none is stored yet, the token stays pending
            // and retryPendingRegistration runs on the next app start.
            // When trust exists, registerDevice re-registers with the new
            // token (server upserts by fcm_token) and updates the stored
            // server key/kid — that is the key-rotation path: a new
            // server key/kid arriving via re-registration replaces the
            // stored trust. No rotation protocol is invented here.
            ServerApi.retryPendingRegistration(context)
        }
    }

    private fun sendAckAndRecordState(
        context: Context,
        commandId: String,
        lockedAtMs: Long,
        methodUsed: String,
    ) {
        val result = sendAckWithOneRetry(context, commandId, lockedAtMs, methodUsed)
        when (result) {
            is AckResult.Acked -> {
                TrustStore.setCommandState(
                    context,
                    commandId,
                    TrustStore.COMMAND_STATE_ACKED,
                )
                audit(context, "LOCK_ACKED")
            }
            is AckResult.Failed -> {
                // Ambiguous outcome: the request may have reached the
                // server before the network failed. Record
                // DELIVERY_UNKNOWN rather than claiming success or
                // failure; a definitive server rejection is
                // COMMAND_FAILED.
                val state = if (result.reason == TrustStore.FAILURE_NO_INTERNET ||
                    result.reason == TrustStore.FAILURE_DEVICE_OFFLINE
                ) {
                    TrustStore.COMMAND_STATE_DELIVERY_UNKNOWN
                } else {
                    TrustStore.COMMAND_STATE_FAILED
                }
                TrustStore.setCommandState(context, commandId, state, result.reason)
                audit(context, "LOCK_ACK_FAILED")
            }
        }
    }

    private fun sendAckWithOneRetry(
        context: Context,
        commandId: String,
        lockedAtMs: Long,
        methodUsed: String,
    ): AckResult {
        val first = ServerApi.sendLockAckDetailed(context, commandId, lockedAtMs, methodUsed)
        if (first is AckResult.Acked) return first
        try {
            Thread.sleep(ACK_RETRY_DELAY_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return first
        }
        return ServerApi.sendLockAckDetailed(context, commandId, lockedAtMs, methodUsed)
    }

    /**
     * Audit helper. AuditLogStore.log never throws (write failures are
     * swallowed inside the store), and only the outcome string is
     * recorded: the audit event shape has no command_id field
     * (correlate via timestamp and the server-side lock_events row).
     * The per-command state in TrustStore carries the command_id.
     */
    private fun audit(context: Context, outcome: String) {
        AuditLogStore.log(
            context,
            AuditLogStore.create(source = "remote_fcm", outcome = outcome),
        )
    }

    companion object {
        const val ACTION_LOCK_DEVICE_NOW = "LOCK_DEVICE_NOW"
        private const val TAG = "SedaLockFCM"
        private const val ACK_RETRY_DELAY_MS = 5_000L

        /** Expiry policy of a remote lock command. */
        enum class LockPolicy {
            /** Expires at expires_at_ms; past it, never executed. */
            IMMEDIATE,

            /** Stored persistently; executed when connectivity returns. */
            LOCK_ON_RECONNECT,
        }

        /**
         * Parses the `lock_policy` message field. The backend sends no
         * such field today (verified against fcm.py 2026-12-04), so the
         * default is Immediate. Only the exact value "lock_on_reconnect"
         * selects Lock-On-Reconnect.
         */
        fun parseLockPolicy(raw: String?): LockPolicy =
            if (raw == "lock_on_reconnect") LockPolicy.LOCK_ON_RECONNECT
            else LockPolicy.IMMEDIATE

        /**
         * Retries a stored Lock-On-Reconnect command when connectivity
         * returns. Called from app start (VoiceLockPlugin.load), boot
         * (onBoot) and on every new FCM delivery. Never throws.
         * The stored command is executed only while its signed expiry
         * still holds; past expires_at_ms it is dropped as
         * COMMAND_EXPIRED and never executed.
         */
        fun retryPendingLockCommand(context: Context) {
            val pending = try {
                TrustStore.getPendingLockCommand(context)
            } catch (_: Exception) {
                null
            } ?: return
            val nowMs = System.currentTimeMillis()
            if (nowMs > pending.expiresAtMs) {
                TrustStore.clearPendingLockCommand(context)
                TrustStore.setCommandState(
                    context,
                    pending.commandId,
                    TrustStore.COMMAND_STATE_EXPIRED,
                    TrustStore.FAILURE_COMMAND_EXPIRED,
                )
                AuditLogStore.log(
                    context,
                    AuditLogStore.create(source = "remote_fcm", outcome = "COMMAND_EXPIRED"),
                )
                return
            }
            // A replayed copy that already executed must not run again.
            if (TrustStore.isNonceSeen(context, pending.nonce)) {
                TrustStore.clearPendingLockCommand(context)
                return
            }
            // Lock-On-Reconnect executes when connectivity returns.
            // Without connectivity the lock could still happen, but its
            // ack could never be delivered — so the command stays stored
            // until the network is back.
            if (!ServerApi.isNetworkAvailable(context)) return
            // Re-verify the stored signature before executing: the
            // pending record is only ever written by this service after
            // a verified receipt, but the check is cheap and closes the
            // loop if the store is ever tampered with.
            val trust = try {
                TrustStore.getServerTrust(context)
            } catch (_: Exception) {
                null
            }
            if (trust == null || trust.deviceId != pending.deviceId) {
                TrustStore.clearPendingLockCommand(context)
                TrustStore.setCommandState(
                    context,
                    pending.commandId,
                    TrustStore.COMMAND_STATE_REJECTED,
                    "REJECTED_NO_TRUST",
                )
                return
            }
            val fields = mapOf(
                "action" to ACTION_LOCK_DEVICE_NOW,
                "command_id" to pending.commandId,
                "device_id" to pending.deviceId,
                "issued_at_ms" to pending.issuedAtMs.toString(),
                "expires_at_ms" to pending.expiresAtMs.toString(),
                "nonce" to pending.nonce,
                "lock_mode" to pending.lockMode,
            )
            if (!CanonicalCrypto.verifyEd25519(
                    fields,
                    pending.signatureEd25519,
                    trust.serverPublicKeyEd25519,
                )
            ) {
                TrustStore.clearPendingLockCommand(context)
                TrustStore.setCommandState(
                    context,
                    pending.commandId,
                    TrustStore.COMMAND_STATE_REJECTED,
                    "REJECTED_BAD_SIGNATURE",
                )
                return
            }
            // The retry owns execution: use a throwaway service instance
            // only for the private helpers (they take Context, no state).
            val service = SedaLockMessagingService()
            TrustStore.setCommandState(
                context,
                pending.commandId,
                TrustStore.COMMAND_STATE_REQUESTED,
            )
            service.executeLockCommand(
                context = context,
                commandId = pending.commandId,
                lockMode = LockMode.fromString(pending.lockMode),
                nonce = pending.nonce,
                issuedAtMs = pending.issuedAtMs,
                expiresAtMs = pending.expiresAtMs,
                signature = pending.signatureEd25519,
                deviceId = pending.deviceId,
                policy = LockPolicy.LOCK_ON_RECONNECT,
                nowMs = nowMs,
            )
            // The pending record is cleared once the command reaches a
            // terminal outcome. GUARD_ACTIVE re-stores it inside
            // executeLockCommand; an accessibility dispatch leaves the
            // service to confirm it, so the record must not linger.
            val state = TrustStore.getCommandState(context, pending.commandId)?.state
            if (state != TrustStore.COMMAND_STATE_DEFERRED) {
                TrustStore.clearPendingLockCommand(context)
            }
        }

        /**
         * Called by Worker B's BootReceiver on BOOT_COMPLETED: re-check the
         * FCM token and re-register if it changed. Never throws.
         * Also retries a stored Lock-On-Reconnect command: boot is one of
         * the moments connectivity may have returned.
         */
        fun onBoot(context: Context) {
            runCatching { retryPendingLockCommand(context) }
            try {
                FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                    if (!task.isSuccessful) {
                        // Record WHY the token could not be obtained, distinctly.
                        val reason = when {
                            !ServerApi.isNetworkAvailable(context) ->
                                TrustStore.FAILURE_DEVICE_OFFLINE
                            GoogleApiAvailability.getInstance()
                                .isGooglePlayServicesAvailable(context) !=
                                com.google.android.gms.common.ConnectionResult.SUCCESS ->
                                TrustStore.FAILURE_NO_GMS
                            else -> TrustStore.FAILURE_NO_INTERNET
                        }
                        TrustStore.setFcmHealth(context, reason)
                        AuditLogStore.log(
                            context,
                            AuditLogStore.create(source = "remote_fcm", outcome = reason),
                        )
                        return@addOnCompleteListener
                    }
                    val token = task.result ?: return@addOnCompleteListener
                    try {
                        if (token != TrustStore.getLastFcmToken(context)) {
                            TrustStore.savePendingFcmToken(context, token)
                            Thread {
                                ServerApi.retryPendingRegistration(context)
                            }.start()
                        }
                    } catch (_: Exception) {
                        // Best-effort only; the next app start retries.
                    }
                }
            } catch (_: Exception) {
                // Firebase not initialised (no google-services.json at build
                // time, or Play services absent): nothing to re-register.
                TrustStore.setFcmHealth(context, TrustStore.FAILURE_NO_GMS)
            }
        }
    }
}
