package ir.sedalock.app.lock

// SedaLock — LockEngine + LockAckDedupe.
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است.
//
// LockEngine is the single choke point for every screen lock in the app
// (ambient guard, remote FCM command, manual lock from the UI, tests).
// It enforces two invariants no caller can bypass:
//
// 1. The 30-second guard. After any successful lock, further lock
//    attempts are suppressed for 30 s. See [GUARD_WINDOW_MS] and
//    [isWithinWindow]. Rationale: a verified voice command, a remote
//    command and a manual tap must never stack into a lock storm, and a
//    replayed command must not re-lock the phone in a tight loop.
//    Semantics (defined here):
//      - The window starts at the moment a lock SUCCEEDS (recordLockAt
//        is called only on success, never on a failed attempt).
//      - The window is [0, 30 s): at exactly 30_000 ms after the lock,
//        [canLockNow] is true again (boundary tested in LockEngineTest).
//      - A clock that jumps backwards fails closed: nowMs < lastLockMs
//        still counts as "within the window" (the subtraction goes
//        negative, which is < GUARD_WINDOW_MS), so a lock is suppressed
//        rather than allowed.
//      - [lockNow] enforces the guard itself and returns
//        LockResult(locked = false, methodUsed = "guard_active") inside
//        the window, so a caller that forgets to check [canLockNow]
//        still cannot lock. Callers that need to tell "suppressed" apart
//        from "failed" must check [canLockNow] first.
// 2. Never a fake success. lockNow returns locked = true only after
//    the platform call actually ran without throwing (device_admin).
//    The accessibility path returns locked = FALSE with state
//    LOCK_API_INVOKED on dispatch: the lock is unconfirmed until the
//    accessibility service reports the performGlobalAction result
//    (LOCK_ACKED / LOCK_FAILED). A missing grant is a LockResult with
//    state ADMIN_NOT_ACTIVE / DEVICE_NOT_SECURE /
//    LOCK_PERMISSION_DENIED and a Persian message, not a silent false
//    and not an exception. Preconditions: Device Admin active AND a
//    secure keyguard set, checked before any platform call. Force-lock
//    only — never wipe-data, never set/reset a password.
//
// NOTE on signatures: the mission text wrote isWithinGuardWindow(nowMs)
// and recordLockAt(nowMs) without a Context, but the last-lock time is
// persisted in SharedPreferences, which needs a Context. The functions
// below therefore take `context` as the first parameter and `nowMs`
// defaults to System.currentTimeMillis(). The pure, JVM-testable core
// is [isWithinWindow] (lastLockMs, nowMs) — see LockEngineTest.

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.util.Log

object LockEngine {

    private const val TAG = "SedaLockEngine"

    private const val GUARD_PREFS = "sedalock_lock_guard"
    private const val KEY_LAST_LOCK_MS = "last_lock_ms"

    /** Length of the post-lock suppression window (30 s). */
    const val GUARD_WINDOW_MS = 30_000L

    /** methodUsed value returned when a lock is suppressed by the guard. */
    const val METHOD_GUARD_ACTIVE = "guard_active"

    /**
     * Exact lock states (R1 §4). Every lock attempt ends in exactly one
     * of these; no code path reports success without a real lock.
     *
     * - ADMIN_NOT_ACTIVE: Device Admin is not enabled for SedaLock.
     * - DEVICE_NOT_SECURE: no secure keyguard (PIN / pattern / password
     *   / biometrics) is set, so a "lock" would not protect anything.
     * - LOCK_PERMISSION_DENIED: the grant was missing at call time, or
     *   the platform refused the lock call (e.g. admin revoked between
     *   the check and the call).
     * - LOCK_API_INVOKED: the platform lock API was invoked (device
     *   admin) or the lock request was dispatched to the accessibility
     *   service. For the accessibility path this is NOT a success: the
     *   outcome is still unconfirmed (see LOCK_STATUS_UNCONFIRMED).
     * - LOCK_STATUS_UNCONFIRMED: an accessibility lock was dispatched
     *   and the performGlobalAction result has not arrived yet. The
     *   accessibility service resolves this to LOCK_ACKED / LOCK_FAILED.
     * - LOCK_ACKED: the lock was confirmed AND the server acknowledged
     *   the lock-ack (remote commands only).
     * - LOCK_FAILED: the lock attempt failed (terminal).
     * - GUARD_ACTIVE: suppressed by the 30 s post-lock guard window —
     *   neither a success nor a failure.
     */
    enum class LockState {
        ADMIN_NOT_ACTIVE,
        DEVICE_NOT_SECURE,
        LOCK_PERMISSION_DENIED,
        LOCK_API_INVOKED,
        LOCK_STATUS_UNCONFIRMED,
        LOCK_ACKED,
        LOCK_FAILED,
        GUARD_ACTIVE,
    }

    /** Result of one lock attempt. `locked` is true only on a real lock. */
    data class LockResult(
        val locked: Boolean,
        val methodUsed: String,
        val state: LockState,
        /** Persian user-facing message; non-null for every failure state. */
        val messageFa: String? = null,
    )

    /**
     * Context a lock attempt carries so the accessibility service can
     * confirm the outcome and send the lock-ack for a remote command.
     * Only the accessibility path uses it (the device-admin path is
     * synchronous and acks in the caller).
     */
    data class PendingAck(val commandId: String, val lockedAtMs: Long)

    // ------------------------------------------------------------------
    // Capability checks
    // ------------------------------------------------------------------

    /** True when the user has enabled SedaLock as a device admin. */
    fun isDeviceAdminActive(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as DevicePolicyManager
        val admin = ComponentName(context, SedaLockDeviceAdminReceiver::class.java)
        return dpm.isAdminActive(admin)
    }

    /**
     * True when a secure keyguard is set (PIN / pattern / password /
     * biometrics). A lock without a secure keyguard protects nothing:
     * anyone could swipe the phone open. Every lock path checks this
     * BEFORE invoking the platform; a missing keyguard is reported as
     * DEVICE_NOT_SECURE, never silently locked "successfully".
     */
    fun isDeviceSecure(context: Context): Boolean {
        val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE)
            as KeyguardManager
        return keyguardManager.isDeviceSecure
    }

    /** True when the user has enabled the SedaLock accessibility service. */
    fun isAccessibilityServiceEnabled(context: Context): Boolean =
        SedaLockAccessibilityService.isEnabled(context)

    // ------------------------------------------------------------------
    // The 30-second guard
    // ------------------------------------------------------------------

    /**
     * Pure window test, JVM-testable: true when [nowMs] is inside the
     * 30 s window that starts at [lastLockMs]. [lastLockMs] <= 0 means
     * "never locked" and is never inside the window.
     */
    fun isWithinWindow(lastLockMs: Long, nowMs: Long): Boolean {
        if (lastLockMs <= 0L) return false
        return nowMs - lastLockMs < GUARD_WINDOW_MS
    }

    /** Reads the persisted last-lock time and applies [isWithinWindow]. */
    fun isWithinGuardWindow(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val lastLockMs = guardPrefs(context).getLong(KEY_LAST_LOCK_MS, 0L)
        return isWithinWindow(lastLockMs, nowMs)
    }

    /** Persists the time of a successful lock. Call only on success. */
    fun recordLockAt(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        guardPrefs(context).edit().putLong(KEY_LAST_LOCK_MS, nowMs).apply()
    }

    /** True when a lock attempt is allowed right now (outside the guard). */
    fun canLockNow(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = !isWithinGuardWindow(context, nowMs)

    // ------------------------------------------------------------------
    // Locking
    // ------------------------------------------------------------------

    /**
     * Locks the screen now via [mode].
     *
     * Preconditions, checked in this order BEFORE any platform call:
     *   1. Device Admin active (device-admin path) / accessibility
     *      service enabled (accessibility path) — else ADMIN_NOT_ACTIVE
     *      / LOCK_PERMISSION_DENIED with a Persian message.
     *   2. Secure keyguard set ([isDeviceSecure]) — else
     *      DEVICE_NOT_SECURE with a Persian message.
     *
     * Results (never a thrown SecurityException for a missing grant —
     * callers read [LockResult.state] instead):
     * - DEVICE_ADMIN: [DevicePolicyManager.lockNow]. Returns locked =
     *   true, state = LOCK_API_INVOKED only when lockNow() returns
     *   without throwing. A SecurityException from the platform (admin
     *   revoked between the check and the call) is caught and reported
     *   as LOCK_PERMISSION_DENIED.
     * - ACCESSIBILITY: dispatches the lock to the enabled
     *   [SedaLockAccessibilityService]. Returns locked = FALSE, state =
     *   LOCK_API_INVOKED: dispatch is not success. The service itself
     *   resolves the outcome to LOCK_ACKED / LOCK_FAILED (and sends the
     *   lock-ack for a remote command) once performGlobalAction returns.
     *   R1 fix: the old code returned locked = true here, claiming
     *   success on dispatch — that is gone.
     *
     * Force-lock ONLY: this engine never wipes data and never sets or
     * resets a password. No wipe-data / reset-password code exists
     * anywhere in the tree (verified by grep, R1 Worker C); the
     * device-admin policies file requests force-lock only.
     *
     * Inside the 30 s guard window returns LockResult(false,
     * "guard_active", GUARD_ACTIVE) without touching the platform.
     */
    fun lockNow(
        context: Context,
        mode: LockMode,
        pendingAck: PendingAck? = null,
    ): LockResult {
        val nowMs = System.currentTimeMillis()
        if (isWithinGuardWindow(context, nowMs)) {
            Log.i(TAG, "Lock suppressed: within 30 s guard window")
            return LockResult(
                locked = false,
                methodUsed = METHOD_GUARD_ACTIVE,
                state = LockState.GUARD_ACTIVE,
                messageFa = "قفل به‌تازگی انجام شده است؛ ۳۰ ثانیه صبر کنید",
            )
        }
        if (!isDeviceSecure(context)) {
            return LockResult(
                locked = false,
                methodUsed = mode.apiValue,
                state = LockState.DEVICE_NOT_SECURE,
                messageFa = "قفل صفحه امن تنظیم نشده است. ابتدا در تنظیمات " +
                    "گوشی، پین، الگو یا رمز عبور برای قفل صفحه تعیین کنید.",
            )
        }
        return when (mode) {
            LockMode.DEVICE_ADMIN -> lockViaDeviceAdmin(context, nowMs)
            LockMode.ACCESSIBILITY -> lockViaAccessibility(context, nowMs, pendingAck)
        }
    }

    private fun lockViaDeviceAdmin(context: Context, nowMs: Long): LockResult {
        if (!isDeviceAdminActive(context)) {
            return LockResult(
                locked = false,
                methodUsed = LockMode.DEVICE_ADMIN.apiValue,
                state = LockState.ADMIN_NOT_ACTIVE,
                messageFa = "دسترسی مدیر دستگاه فعال نیست. لطفاً از تنظیمات، " +
                    "سپر صوتی را به‌عنوان مدیر دستگاه فعال کنید.",
            )
        }
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as DevicePolicyManager
        try {
            dpm.lockNow()
        } catch (e: SecurityException) {
            Log.e(TAG, "DevicePolicyManager.lockNow refused", e)
            return LockResult(
                locked = false,
                methodUsed = LockMode.DEVICE_ADMIN.apiValue,
                state = LockState.LOCK_PERMISSION_DENIED,
                messageFa = "اجازهٔ قفل دستگاه رد شد؛ دسترسی مدیر دستگاه " +
                    "را بررسی کنید و دوباره تلاش کنید.",
            )
        }
        recordLockAt(context, nowMs)
        return LockResult(
            locked = true,
            methodUsed = LockMode.DEVICE_ADMIN.apiValue,
            state = LockState.LOCK_API_INVOKED,
        )
    }

    private fun lockViaAccessibility(
        context: Context,
        nowMs: Long,
        pendingAck: PendingAck?,
    ): LockResult {
        if (!SedaLockAccessibilityService.isEnabled(context)) {
            return LockResult(
                locked = false,
                methodUsed = LockMode.ACCESSIBILITY.apiValue,
                state = LockState.LOCK_PERMISSION_DENIED,
                messageFa = "سرویس دسترس‌پذیری سپر صوتی فعال نیست. لطفاً آن را از " +
                    "تنظیمات دسترس‌پذیری فعال کنید.",
            )
        }
        // Dispatch only. locked = false: the lock is NOT confirmed yet.
        // The service resolves LOCK_API_INVOKED to LOCK_ACKED /
        // LOCK_FAILED (state LOCK_STATUS_UNCONFIRMED until then) and,
        // for a remote command, sends the lock-ack itself.
        // recordLockAt is NOT called here: the guard window starts only
        // when the service confirms the lock actually happened.
        SedaLockAccessibilityService.requestLock(context, pendingAck)
        return LockResult(
            locked = false,
            methodUsed = LockMode.ACCESSIBILITY.apiValue,
            state = LockState.LOCK_API_INVOKED,
            messageFa = "درخواست قفل با دسترس‌پذیری ارسال شد؛ نتیجهٔ آن هنوز تأیید نشده است.",
        )
    }

    private fun guardPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(
            GUARD_PREFS,
            Context.MODE_PRIVATE,
        )
}

// --------------------------------------------------------------------------
// Lock-ack dedupe.
//
// A remote lock command carries a command_id. The lock-ack for that id
// must be sent AT MOST ONCE, even if the FCM command is delivered twice
// or the process dies mid-ack. Semantics (defined here):
//   - [LockAckDedupe.claim] records the id in a persisted "pending" set
//     and returns true only the first time; a duplicate returns false
//     and the caller must NOT send the ack again.
//   - [LockAckDedupe.markAcked] moves the id from "pending" to a
//     persisted "acked" set (capped at 200 ids, oldest dropped first)
//     once the ack has actually been sent. The claim survives process
//     death until it is acked, so a crash between claim and ack leaves
//     the id pending — and a re-delivered command still cannot produce
//     a second ack, because claim() returns false for pending ids too.
//   - [LockAckDedupe.hasAcked] reports whether the id was acked.
// The in-memory sets are the source of truth for the pure-JVM tests;
// [fromContext] wires them to SharedPreferences for production. The
// sets MUST be insertion-ordered (LinkedHashSet) so the 200-id cap
// drops the oldest id first.
// --------------------------------------------------------------------------

class LockAckDedupe(
    private val pending: MutableSet<String>,
    private val acked: MutableSet<String>,
    private val persist: () -> Unit = {},
) {

    /**
     * Claims [commandId] for acking. Returns true only the first time
     * this id is seen; false for duplicates (pending or already acked).
     * Blank ids are never claimed.
     */
    @Synchronized
    fun claim(commandId: String): Boolean {
        if (commandId.isBlank()) return false
        if (commandId in pending || commandId in acked) return false
        pending.add(commandId)
        trim(pending)
        persist()
        return true
    }

    /** Marks [commandId] as acked (moves it from pending to acked). */
    @Synchronized
    fun markAcked(commandId: String) {
        if (commandId.isBlank()) return
        pending.remove(commandId)
        acked.add(commandId)
        trim(acked)
        persist()
    }

    /** True when [commandId] was already acked. */
    @Synchronized
    fun hasAcked(commandId: String): Boolean = commandId in acked

    private fun trim(set: MutableSet<String>) {
        while (set.size > MAX_ACKED_IDS) {
            val oldest = set.firstOrNull() ?: break
            set.remove(oldest)
        }
    }

    companion object {
        const val MAX_ACKED_IDS = 200

        private const val ACK_PREFS = "sedalock_lock_ack"
        private const val KEY_PENDING_IDS = "pending_ids"
        private const val KEY_ACKED_IDS = "acked_ids"

        /** Production instance backed by SharedPreferences. */
        fun fromContext(context: Context): LockAckDedupe {
            val prefs = context.applicationContext.getSharedPreferences(
                ACK_PREFS,
                Context.MODE_PRIVATE,
            )
            val pending = decode(prefs.getString(KEY_PENDING_IDS, null))
            val acked = decode(prefs.getString(KEY_ACKED_IDS, null))
            val persist = {
                prefs.edit()
                    .putString(KEY_PENDING_IDS, encode(pending))
                    .putString(KEY_ACKED_IDS, encode(acked))
                    .apply()
            }
            return LockAckDedupe(pending, acked, persist)
        }

        private fun decode(raw: String?): LinkedHashSet<String> {
            val out = LinkedHashSet<String>()
            if (raw.isNullOrBlank()) return out
            raw.split('\n').forEach { id ->
                val trimmed = id.trim()
                if (trimmed.isNotEmpty()) out.add(trimmed)
            }
            return out
        }

        private fun encode(ids: Set<String>): String = ids.joinToString("\n")
    }
}
