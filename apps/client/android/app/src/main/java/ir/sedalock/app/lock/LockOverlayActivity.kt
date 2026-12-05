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
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import ir.sedalock.app.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LockOverlayActivity : Activity() {

    // Fires exactly when the user unlocks the keyguard (see onCreate).
    private var unlockReceiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
        )

        // ISSUE 1 — the overlay rendered as a blank white page with only
        // a small logo and the lock time. Root cause: this activity uses
        // the app launch theme (AppTheme.NoActionBarLaunch, parent
        // Theme.SplashScreen), whose `android:background` is the white
        // splash drawable. A theme-level background is inherited by
        // every view that does not set its own, so the overlay's
        // TextViews painted the white splash (small centred logo)
        // behind their text: the white title vanished on white, the
        // grey hint was near-invisible, and only the grey lock-time
        // line read. Fix: paint the window and every view explicitly
        // so no theme drawable can show through, whatever the theme.
        val overlayBackground = Color.parseColor("#121212")
        window.setBackgroundDrawable(ColorDrawable(overlayBackground))
        window.decorView.setBackgroundColor(overlayBackground)

        val lockTimeMs = intent.getLongExtra(
            EXTRA_LOCK_TIME_MS,
            System.currentTimeMillis(),
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(overlayBackground)
        }

        val title = TextView(this).apply {
            text = getString(R.string.overlay_title)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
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
            setBackgroundColor(Color.TRANSPARENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
        }

        // R1 §6: NO dismiss control. The old "open app" button is gone:
        // nothing on this screen may close it. The only way out is a
        // verified unlock (see onResume).
        val hint = TextView(this).apply {
            text = getString(R.string.overlay_unlock_hint)
            setTextColor(Color.parseColor("#BDBDBD"))
            setBackgroundColor(Color.TRANSPARENT)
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
        setContentView(
            root,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // ISSUE 1 (second half) — after unlocking, the user stayed on
        // the overlay instead of landing in the app. onResume alone
        // cannot dismiss it: an activity shown over the lock screen is
        // already resumed while locked, so dismissing the keyguard does
        // not reliably deliver another onResume. ACTION_USER_PRESENT
        // fires exactly when the user unlocks — finish on it; the
        // onResume keyguard check below stays as a second path.
        unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_USER_PRESENT) {
                    finish()
                }
            }
        }
        ContextCompat.registerReceiver(
            this,
            unlockReceiver,
            IntentFilter(Intent.ACTION_USER_PRESENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onDestroy() {
        unlockReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        unlockReceiver = null
        super.onDestroy()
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
