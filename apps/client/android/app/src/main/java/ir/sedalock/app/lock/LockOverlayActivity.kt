package ir.sedalock.app.lock

// SedaLock — LockOverlayActivity.
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
//
// Minimal activity shown over the lock screen when a remote lock is
// dispatched (Worker C calls [start]). It is an information screen
// only — it does NOT unlock anything and it does NOT bypass the
// keyguard.
//
// Window flags: showWhenLocked + turnScreenOn ONLY. No
// dismiss-keyguard flags, no FLAG_SHOW_WHEN_LOCKED bypass tricks, no
// keyguard dismissal of any kind. The device stays locked; the user
// still has to unlock the device to use the phone.
//
// R1 §6 — NEVER DISMISSIBLE BY THE USER. There is no button, no tap
// target and no back-press handler that closes this overlay: the old
// "باز کردن سپر صوتی" button (which launched MainActivity and
// finished the overlay) is REMOVED, and [onBackPressed] is a no-op.
// The overlay finishes ONLY in [onResume] when the keyguard reports
// unlocked — i.e. only on a verified unlock. Layout is built in code
// — no XML layout needed.

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import ir.sedalock.app.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LockOverlayActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
        )

        val lockTimeMs = intent.getLongExtra(
            EXTRA_LOCK_TIME_MS,
            System.currentTimeMillis(),
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val title = TextView(this).apply {
            text = getString(R.string.overlay_title)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }

        val timeFormat = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.getDefault())
        val time = TextView(this).apply {
            text = getString(
                R.string.overlay_lock_time,
                timeFormat.format(Date(lockTimeMs)),
            )
            setTextColor(Color.parseColor("#BDBDBD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
        }

        // R1 §6: NO dismiss control. The old "open app" button is gone:
        // nothing on this screen may close it. The only way out is a
        // verified unlock (see onResume).
        val hint = TextView(this).apply {
            text = getString(R.string.overlay_unlock_hint)
            setTextColor(Color.parseColor("#BDBDBD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
        }

        val titleParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(16) }
        val timeParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(32) }
        val hintParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { gravity = Gravity.CENTER }

        root.addView(title, titleParams)
        root.addView(time, timeParams)
        root.addView(hint, hintParams)
        setContentView(root)
    }

    /**
     * Back press must not dismiss the overlay. The overlay closes only
     * when the keyguard reports unlocked (onResume).
     */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // Intentional no-op: never dismissible by the user.
    }

    override fun onResume() {
        super.onResume()
        // The user unlocked the device: this overlay has done its job.
        val keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguardManager.isKeyguardLocked) {
            finish()
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()

    companion object {
        const val EXTRA_LOCK_TIME_MS = "lock_time_ms"
        const val EXTRA_SOURCE = "source"

        /**
         * Shows the overlay. [source] is "remote_fcm" for a remote lock
         * (other callers pass their own audit source). The activity is
         * exported=false with no intent filters — only in-app callers
         * can launch it.
         */
        fun start(context: Context, lockTimeMs: Long, source: String) {
            val intent = Intent(context, LockOverlayActivity::class.java)
                .putExtra(EXTRA_LOCK_TIME_MS, lockTimeMs)
                .putExtra(EXTRA_SOURCE, source)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
