package ir.sedalock.app.lock

// SedaLock — SedaLockDeviceAdminReceiver.
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است.
//
// Device-admin receiver. ONLY the force-lock policy is ever requested
// (see res/xml/device_admin_policies.xml — <force-lock /> and nothing
// else). This receiver never wipes data, never resets a password, and
// never requests those policies.
//
// Disclosure shown to the user before activation (OnboardingWizard step 3,
// mirrored in res/values/strings.xml `device_admin_disclosure`):
// «سپر صوتی از دسترسی مدیر دستگاه صرفاً برای قفل فوری صفحه استفاده می‌کند
// و هیچ دسترسی به پاک‌کردن اطلاعات ندارد.»

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class SedaLockDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Log.i(TAG, "Device admin enabled")
        AuditLogStore.log(
            context,
            AuditLogStore.create(source = "manual", outcome = "ADMIN_ENABLED"),
        )
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        // Admin revoked: the device_admin lock path is gone until the user
        // re-enables it. The guard keeps running on the accessibility path
        // if that is the configured mode; nothing here re-enables admin
        // silently.
        Log.w(TAG, "Device admin disabled — device_admin locking unavailable")
        AuditLogStore.log(
            context,
            AuditLogStore.create(source = "manual", outcome = "ADMIN_DISABLED"),
        )
    }

    companion object {
        private const val TAG = "SedaLockAdmin"
    }
}
