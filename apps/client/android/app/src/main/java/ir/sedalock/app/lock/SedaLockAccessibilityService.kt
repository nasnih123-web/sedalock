package ir.sedalock.app.lock

// SedaLock — SedaLockAccessibilityService.
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
//
// Accessibility service used for ONE purpose: performing
// GLOBAL_ACTION_LOCK_SCREEN when [LockEngine] asks for it. The service
// never reads screen content, never observes accessibility events, and
// never performs any other global action.
//
// R1 §5 — OPTIONAL EXPERIMENT ONLY. This path is never the default
// lock path (Device Admin is), it runs only when the user explicitly
// selected it or a signed remote command explicitly names it, and it
// NEVER reports success on dispatch: LockEngine returns
// LOCK_API_INVOKED (locked = false) and this service resolves the
// outcome to LOCK_ACKED / LOCK_FAILED once performGlobalAction
// returns. No "fingerprint preserved" guarantee is made anywhere:
// the keyguard is left exactly as the user set it.
//
// Config choice (res/xml/accessibility_service_config.xml), documented:
//   - accessibilityEventTypes="typeAllMask": the service does no
//     event-driven work, but the framework keeps an accessibility
//     service bound and able to performGlobalAction only when an event
//     type set is declared; typeAllMask is what most lock apps declare
//     for this reason. No event is ever consumed here —
//     onAccessibilityEvent is an intentional no-op.
//   - canRetrieveWindowContent="false": the service cannot (and does
//     not) read any window content. This is the privacy guarantee.
//   - accessibilityFeedbackType="feedbackGeneric",
//     accessibilityFlags="flagDefault": minimal, no spoken/visual/
//     haptic feedback, no touch-exploration or filter-key requests.
//
// Trigger path: LockEngine calls [requestLock], which sends an explicit
// in-app broadcast (setPackage, not exported). The service registers
// the receiver in onServiceConnected with RECEIVER_NOT_EXPORTED, so no
// other app can trigger a lock through it.
//
// Confirmation path (R1 §4): the broadcast may carry a remote
// command id ([EXTRA_COMMAND_ID]) and its lock time. After
// performGlobalAction returns, the service — and only the service —
// knows whether the lock happened: on success it records the lock
// time (starting LockEngine's 30 s guard window), audits LOCK_ACKED,
// shows the lock overlay and sends the signed lock-ack to the server
// (one retry after 5 s); on failure it audits LOCK_FAILED and records
// the command state COMMAND_FAILED. Nothing before this point may
// claim the phone is locked.

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import ir.sedalock.app.fcm.ServerApi
import ir.sedalock.app.fcm.TrustStore

class SedaLockAccessibilityService : AccessibilityService() {

    private var lockReceiver: BroadcastReceiver? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ACTION_REQUEST_LOCK) return
                val commandId = intent.getStringExtra(EXTRA_COMMAND_ID).orEmpty()
                val lockedAtMs = intent.getLongExtra(
                    EXTRA_LOCKED_AT_MS,
                    System.currentTimeMillis(),
                )
                val performed = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                Log.i(TAG, "GLOBAL_ACTION_LOCK_SCREEN performed=$performed")
                if (!performed) {
                    AuditLogStore.log(
                        context,
                        AuditLogStore.create(
                            source = "manual",
                            outcome = "LOCK_FAILED",
                        ),
                    )
                    if (commandId.isNotBlank()) {
                        TrustStore.setCommandState(
                            context,
                            commandId,
                            TrustStore.COMMAND_STATE_FAILED,
                            "LOCK_FAILED",
                        )
                    }
                    return
                }
                // Confirmed lock only from here on. The 30 s guard window
                // starts at the confirmed lock, not at dispatch.
                LockEngine.recordLockAt(context, lockedAtMs)
                runCatching { TrustStore.setLastLockAtMs(context, lockedAtMs) }
                AuditLogStore.log(
                    context,
                    AuditLogStore.create(
                        source = "manual",
                        outcome = "LOCK_ACKED",
                    ),
                )
                if (commandId.isBlank()) return
                // Remote command: show the overlay and send the signed
                // lock-ack, like the messaging service does for the
                // device-admin path. One retry after 5 s, then give up.
                try {
                    LockOverlayActivity.start(context, lockedAtMs, "remote_fcm")
                } catch (e: Exception) {
                    Log.e(TAG, "Could not show lock overlay", e)
                }
                Thread {
                    val acked = sendAckWithOneRetry(
                        context,
                        commandId,
                        lockedAtMs,
                        LockMode.ACCESSIBILITY.apiValue,
                    )
                    TrustStore.setCommandState(
                        context,
                        commandId,
                        if (acked) TrustStore.COMMAND_STATE_ACKED
                        else TrustStore.COMMAND_STATE_FAILED,
                        if (acked) null else "LOCK_ACK_FAILED",
                    )
                }.start()
            }
        }
        lockReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(ACTION_REQUEST_LOCK),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /**
     * Intentional no-op: this service locks on request only and never
     * reacts to accessibility events.
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No event-driven work.
    }

    /** Intentional no-op: there is nothing interruptible here. */
    override fun onInterrupt() {
        // Nothing to interrupt.
    }

    override fun onDestroy() {
        lockReceiver?.let { unregisterReceiver(it) }
        lockReceiver = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SedaLockA11y"

        /** In-app broadcast action that asks this service to lock. */
        const val ACTION_REQUEST_LOCK = "ir.sedalock.app.lock.ACTION_REQUEST_LOCK"

        /** Broadcast extra: remote command id this lock belongs to, if any. */
        const val EXTRA_COMMAND_ID = "command_id"

        /** Broadcast extra: lock time (ms) recorded for the ack. */
        const val EXTRA_LOCKED_AT_MS = "locked_at_ms"

        private const val ACK_RETRY_DELAY_MS = 5_000L

        /**
         * Asks the service to lock the screen. Fire-and-forget: the
         * caller must have checked [isEnabled] first (LockEngine does),
         * and the service audits the performGlobalAction result itself.
         * [pendingAck] carries a remote command id so the service can
         * send that command's lock-ack once the lock is CONFIRMED —
         * never on dispatch.
         */
        fun requestLock(context: Context, pendingAck: LockEngine.PendingAck? = null) {
            val intent = Intent(ACTION_REQUEST_LOCK).setPackage(context.packageName)
            if (pendingAck != null) {
                intent.putExtra(EXTRA_COMMAND_ID, pendingAck.commandId)
                intent.putExtra(EXTRA_LOCKED_AT_MS, pendingAck.lockedAtMs)
            }
            context.sendBroadcast(intent)
        }

        /** Sends the signed lock-ack; one retry after 5 s. True only if acked. */
        private fun sendAckWithOneRetry(
            context: Context,
            commandId: String,
            lockedAtMs: Long,
            methodUsed: String,
        ): Boolean {
            if (ServerApi.sendLockAck(context, commandId, lockedAtMs, methodUsed)) return true
            try {
                Thread.sleep(ACK_RETRY_DELAY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            return ServerApi.sendLockAck(context, commandId, lockedAtMs, methodUsed)
        }

        /** True when the user has enabled this service in system settings. */
        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val expected = ComponentName(
                context,
                SedaLockAccessibilityService::class.java,
            ).flattenToString()
            return enabled.split(':').any { it == expected }
        }
    }
}
