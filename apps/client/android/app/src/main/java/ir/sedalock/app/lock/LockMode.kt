package ir.sedalock.app.lock

// SedaLock — LockMode.
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است.
//
// Lock modes. The [apiValue] strings MUST match the server and the
// TypeScript bridge (`LockEngineMode` in `voiceLockPlugin.ts`) exactly:
// "device_admin" and "accessibility". Never rename them.

/**
 * How the device screen is locked.
 *
 * - [DEVICE_ADMIN]: [android.app.admin.DevicePolicyManager.lockNow] via
 *   [SedaLockDeviceAdminReceiver]. Needs the user to enable SedaLock as a
 *   device admin in system settings. THIS IS THE DEFAULT AND THE ONLY
 *   LOCK PATH: every stored/unknown mode fails closed to DEVICE_ADMIN.
 * - [ACCESSIBILITY]: [android.accessibilityservice.AccessibilityService.performGlobalAction]
 *   with `GLOBAL_ACTION_LOCK_SCREEN` via [SedaLockAccessibilityService].
 *   Needs the user to enable the SedaLock accessibility service.
 *   OPTIONAL EXPERIMENT ONLY (R1 §5): it is never the default lock
 *   path, it is used only when the user explicitly selected it (stored
 *   guard config) or a signed remote command explicitly names it, and
 *   it reports LOCK_API_INVOKED on dispatch — never success — until
 *   the service confirms the outcome. NO "fingerprint preserved" or
 *   any biometric guarantee is made anywhere for this path: locking
 *   via accessibility leaves the keyguard exactly as the user set it.
 */
enum class LockMode(val apiValue: String) {
    DEVICE_ADMIN("device_admin"),
    ACCESSIBILITY("accessibility");

    companion object {
        /**
         * Parses a stored / received mode string. Any unknown value fails
         * closed to [DEVICE_ADMIN]: the mode that needs an explicit user
         * grant in system settings and whose failure mode is a loud
         * SecurityException instead of a silent no-op.
         */
        fun fromString(value: String): LockMode =
            if (value == ACCESSIBILITY.apiValue) ACCESSIBILITY else DEVICE_ADMIN
    }
}
