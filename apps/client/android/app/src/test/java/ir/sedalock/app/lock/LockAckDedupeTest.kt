package ir.sedalock.app.lock

// SedaLock — LockAckDedupe unit tests (pure JVM, JUnit4).
//
// !!! NOT RUN HERE — این تست‌ها در این ماشین اجرا نشده‌اند !!!
// این VM نه Java دارد، نه Kotlin compiler و نه Gradle؛ پس نه کامپایل
// شده‌اند، نه اجرا. نخستین بیلد Gradle (testDebugUnitTest) دروازهٔ
// راستی‌آزمایی آن‌هاست.
//
// Exercises the in-memory core of LockAckDedupe (LinkedHashSet-backed,
// no Context) — the same logic LockAckDedupe.fromContext wires to
// SharedPreferences for production.

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockAckDedupeTest {

    private fun dedupe(): LockAckDedupe =
        LockAckDedupe(linkedSetOf(), linkedSetOf())

    @Test
    fun claim_firstTimeReturnsTrue() {
        assertTrue(dedupe().claim("cmd-1"))
    }

    @Test
    fun claim_sameCommandIdTwiceSecondIsSuppressed() {
        val dedupe = dedupe()
        assertTrue(dedupe.claim("cmd-1"))
        assertFalse(dedupe.claim("cmd-1"))
    }

    @Test
    fun claim_differentIdsAreIndependent() {
        val dedupe = dedupe()
        assertTrue(dedupe.claim("cmd-1"))
        assertTrue(dedupe.claim("cmd-2"))
        assertFalse(dedupe.claim("cmd-1"))
        assertFalse(dedupe.claim("cmd-2"))
    }

    @Test
    fun claim_afterMarkAckedStillSuppressed() {
        val dedupe = dedupe()
        assertTrue(dedupe.claim("cmd-1"))
        dedupe.markAcked("cmd-1")
        assertTrue(dedupe.hasAcked("cmd-1"))
        assertFalse(dedupe.claim("cmd-1"))
    }

    @Test
    fun claim_blankIdNeverClaimed() {
        val dedupe = dedupe()
        assertFalse(dedupe.claim(""))
        assertFalse(dedupe.claim("   "))
    }

    @Test
    fun markAcked_unknownIdIsRecordedAsAcked() {
        // An ack for an id that was never claimed (e.g. restored state)
        // still suppresses a later duplicate claim for that id.
        val dedupe = dedupe()
        dedupe.markAcked("cmd-9")
        assertTrue(dedupe.hasAcked("cmd-9"))
        assertFalse(dedupe.claim("cmd-9"))
    }
}
