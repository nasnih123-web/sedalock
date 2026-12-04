// SedaLock — unit tests for the pure TTL check CanonicalCrypto.isCommandFresh.
//
// UNCOMPILED / UNRUN HERE: this VM has no JVM at all, so these tests have
// never been executed. Run with `./gradlew testDebugUnitTest` on a machine
// with the Android SDK + JDK. The function is pure (no Android dependency),
// so these tests run on a plain JVM.
//
// Server rule (fcm.py + config.py): expires_at_ms = issued_at_ms + 90000.
// Accepted window for nowMs: [issued_at_ms - 5000, expires_at_ms]
// (5 s clock skew, issued side only). The declared window itself must be
// positive and at most 90000 ms.
package ir.sedalock.app.fcm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandFreshnessTest {

    @Test
    fun `valid command in the middle of its window`() {
        assertTrue(CanonicalCrypto.isCommandFresh(issuedAtMs = 1_000, expiresAtMs = 91_000, nowMs = 50_000))
    }

    @Test
    fun `now exactly at issued_at_ms is fresh`() {
        assertTrue(CanonicalCrypto.isCommandFresh(issuedAtMs = 1_000, expiresAtMs = 91_000, nowMs = 1_000))
    }

    @Test
    fun `now exactly at expires_at_ms is fresh`() {
        assertTrue(CanonicalCrypto.isCommandFresh(issuedAtMs = 1_000, expiresAtMs = 91_000, nowMs = 91_000))
    }

    @Test
    fun `now exactly 5s before issued_at_ms is fresh (skew boundary)`() {
        assertTrue(CanonicalCrypto.isCommandFresh(issuedAtMs = 10_000, expiresAtMs = 100_000, nowMs = 5_000))
    }

    @Test
    fun `now 5001ms before issued_at_ms is stale`() {
        assertFalse(CanonicalCrypto.isCommandFresh(issuedAtMs = 10_000, expiresAtMs = 100_000, nowMs = 4_999))
    }

    @Test
    fun `now 1ms after expires_at_ms is stale`() {
        assertFalse(CanonicalCrypto.isCommandFresh(issuedAtMs = 1_000, expiresAtMs = 91_000, nowMs = 91_001))
    }

    @Test
    fun `window of exactly 90000ms is allowed`() {
        assertTrue(CanonicalCrypto.isCommandFresh(issuedAtMs = 1_000, expiresAtMs = 91_000, nowMs = 50_000))
    }

    @Test
    fun `window of 90001ms is rejected even if now is inside it`() {
        assertFalse(CanonicalCrypto.isCommandFresh(issuedAtMs = 1_000, expiresAtMs = 91_001, nowMs = 50_000))
    }

    @Test
    fun `zero-length window is rejected`() {
        assertFalse(CanonicalCrypto.isCommandFresh(issuedAtMs = 1_000, expiresAtMs = 1_000, nowMs = 1_000))
    }

    @Test
    fun `negative window is rejected`() {
        assertFalse(CanonicalCrypto.isCommandFresh(issuedAtMs = 91_000, expiresAtMs = 1_000, nowMs = 50_000))
    }

    @Test
    fun `one-millisecond window is allowed`() {
        assertTrue(CanonicalCrypto.isCommandFresh(issuedAtMs = 1_000, expiresAtMs = 1_001, nowMs = 1_000))
    }
}
