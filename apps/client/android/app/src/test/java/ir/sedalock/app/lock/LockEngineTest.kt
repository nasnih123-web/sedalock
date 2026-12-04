package ir.sedalock.app.lock

// SedaLock — LockEngine unit tests (pure JVM, JUnit4).
//
// !!! NOT RUN HERE — این تست‌ها در این ماشین اجرا نشده‌اند !!!
// این VM نه Java دارد، نه Kotlin compiler و نه Gradle؛ پس نه کامپایل
// شده‌اند، نه اجرا. نخستین بیلد Gradle (testDebugUnitTest) دروازهٔ
// راستی‌آزمایی آن‌هاست.
//
// Covers the 30 s guard (pure core LockEngine.isWithinWindow — the
// SharedPreferences-backed wrappers need a Context and cannot run on
// the JVM) and the LockMode string contract.

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockEngineTest {

    // -- LockMode contract --------------------------------------------

    @Test
    fun fromString_accessibility() {
        assertEquals(LockMode.ACCESSIBILITY, LockMode.fromString("accessibility"))
    }

    @Test
    fun fromString_deviceAdmin() {
        assertEquals(LockMode.DEVICE_ADMIN, LockMode.fromString("device_admin"))
    }

    @Test
    fun fromString_unknownFailsClosedToDeviceAdmin() {
        assertEquals(LockMode.DEVICE_ADMIN, LockMode.fromString("garbage"))
        assertEquals(LockMode.DEVICE_ADMIN, LockMode.fromString(""))
    }

    @Test
    fun apiValuesMatchServerAndTsBridge() {
        assertEquals("device_admin", LockMode.DEVICE_ADMIN.apiValue)
        assertEquals("accessibility", LockMode.ACCESSIBILITY.apiValue)
    }

    // -- 30 s guard: pure core ----------------------------------------

    @Test
    fun guard_neverLockedIsOutsideWindow() {
        assertFalse(LockEngine.isWithinWindow(0L, 1_000L))
    }

    @Test
    fun guard_insideWindowJustAfterLock() {
        assertTrue(LockEngine.isWithinWindow(1_000L, 1_001L))
    }

    @Test
    fun guard_insideWindowAt29Seconds() {
        assertTrue(LockEngine.isWithinWindow(1_000L, 1_000L + 29_000L))
    }

    @Test
    fun guard_boundaryAtExactly30SecondsIsOutsideWindow() {
        // The window is [0, 30 s): at exactly 30_000 ms after the lock,
        // locking is allowed again.
        assertFalse(LockEngine.isWithinWindow(1_000L, 1_000L + 30_000L))
    }

    @Test
    fun guard_outsideWindowAfter31Seconds() {
        assertFalse(LockEngine.isWithinWindow(1_000L, 1_000L + 31_000L))
    }

    @Test
    fun guard_clockJumpBackwardsFailsClosed() {
        // nowMs < lastLockMs: the subtraction goes negative, which is
        // < GUARD_WINDOW_MS, so the attempt is suppressed, not allowed.
        assertTrue(LockEngine.isWithinWindow(50_000L, 1_000L))
    }

    @Test
    fun guard_windowLengthIs30Seconds() {
        assertEquals(30_000L, LockEngine.GUARD_WINDOW_MS)
    }
}
