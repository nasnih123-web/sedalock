package ir.sedalock.app.lock

// SedaLock — SafeModeBootReceiver.
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
//
// R1 §7 — this receiver NEVER starts the guard. After a reboot (and
// after the app is replaced/updated), an armed guard is NOT restarted:
// the receiver only records the persisted GUARD_NEEDS_USER_ACTIVATION
// state (GuardService.needsUserActivation) so the UI can prompt the
// user to re-activate it. A reboot must never silently start the
// microphone. An unarmed guard stays off across reboots.
//
// The receiver is deliberately NOT directBootAware: the guard config
// lives in EncryptedSharedPreferences (Worker C's TrustStore), which
// is credential-encrypted and unavailable before the first unlock, so
// this receiver only runs on the normal post-unlock BOOT_COMPLETED.
//
// The FCM token re-check (SedaLockMessagingService.onBoot) still runs
// here: re-registering a rotated token is network-only, not a guard
// start, and a stale token would silently break remote lock.

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import ir.sedalock.app.fcm.SedaLockMessagingService

class SafeModeBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        Log.i(TAG, "Boot/package-replaced received: $action")

        // R1 §7: NEVER auto-start the guard from boot. If it was armed
        // when the device went down, surface GUARD_NEEDS_USER_ACTIVATION
        // (persisted; the UI reads it via getGuardStatus) and wait for
        // the user to re-activate it. If it was not armed, stay stopped.
        try {
            if (GuardService.isArmed(context)) {
                Log.i(TAG, "Guard was armed — flagging GUARD_NEEDS_USER_ACTIVATION, not starting")
                GuardService.setNeedsUserActivation(context)
                AuditLogStore.log(
                    context,
                    AuditLogStore.create(
                        source = "system",
                        outcome = "GUARD_NEEDS_USER_ACTIVATION",
                    ),
                )
            } else {
                Log.i(TAG, "Guard was not armed — staying stopped")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to flag guard re-activation after boot", e)
        }

        try {
            SedaLockMessagingService.onBoot(context)
        } catch (e: Exception) {
            Log.e(TAG, "FCM token re-check after boot failed", e)
        }
    }

    companion object {
        private const val TAG = "SedaLockBoot"
    }
}
