// SedaLock — unit tests for CanonicalCrypto.
//
// UNCOMPILED / UNRUN HERE: this VM has no JVM at all, so these tests have
// never been executed. They are written against the plain-JVM-runnable
// surface of CanonicalCrypto (canonicalString is pure; sign/verify go
// through the B64 helper, which uses java.util.Base64 on the JVM). Run with
// `./gradlew testDebugUnitTest` on a machine with the Android SDK + JDK.
// The sign/verify tests use a FIXED test-only seed (bytes 0..31). It is not
// a production key and must never be used outside tests.
package ir.sedalock.app.fcm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalCryptoTest {

    @Test
    fun `canonicalString sorts keys and joins k=v lines with newline`() {
        // Lock-command fields, deliberately inserted out of order.
        val fields = linkedMapOf(
            "nonce" to "abc123",
            "lock_mode" to "device_admin",
            "action" to "LOCK_DEVICE_NOW",
            "expires_at_ms" to "2000",
            "device_id" to "d-1",
            "issued_at_ms" to "1000",
            "command_id" to "c-1",
        )
        val expected =
            "action=LOCK_DEVICE_NOW\n" +
                "command_id=c-1\n" +
                "device_id=d-1\n" +
                "expires_at_ms=2000\n" +
                "issued_at_ms=1000\n" +
                "lock_mode=device_admin\n" +
                "nonce=abc123"
        assertEquals(expected, CanonicalCrypto.canonicalString(fields))
    }

    @Test
    fun `canonicalString of lock-ack fields matches server order`() {
        // devices.py builds {command_id, device_id, locked_at_epoch_ms,
        // lock_method_used} — already alphabetical; the canonical string
        // must be exactly this.
        val fields = mapOf(
            "command_id" to "cmd-9",
            "device_id" to "dev-7",
            "locked_at_epoch_ms" to "1795000000000",
            "lock_method_used" to "device_admin",
        )
        val expected =
            "command_id=cmd-9\n" +
                "device_id=dev-7\n" +
                "locked_at_epoch_ms=1795000000000\n" +
                "lock_method_used=device_admin"
        assertEquals(expected, CanonicalCrypto.canonicalString(fields))
    }

    @Test
    fun `canonicalString of empty map is empty string`() {
        assertEquals("", CanonicalCrypto.canonicalString(emptyMap()))
    }

    @Test
    fun `canonicalString of single field has no newline`() {
        assertEquals("action=LOCK_DEVICE_NOW", CanonicalCrypto.canonicalString(mapOf("action" to "LOCK_DEVICE_NOW")))
    }

    @Test
    fun `sign then verify round-trips with fixed test seed`() {
        val seed = ByteArray(32) { it.toByte() } // TEST ONLY: bytes 0..31
        val fields = mapOf(
            "action" to "LOCK_DEVICE_NOW",
            "command_id" to "c-1",
            "device_id" to "d-1",
            "expires_at_ms" to "2000",
            "issued_at_ms" to "1000",
            "lock_mode" to "device_admin",
            "nonce" to "abc123",
        )
        val signature = CanonicalCrypto.signEd25519(fields, seed)
        val publicKeyB64 = B64.encode(CanonicalCrypto.publicKeyFromSeed(seed))
        assertEquals(32, CanonicalCrypto.publicKeyFromSeed(seed).size)
        assertTrue(CanonicalCrypto.verifyEd25519(fields, signature, publicKeyB64))
    }

    @Test
    fun `verify rejects a tampered field`() {
        val seed = ByteArray(32) { it.toByte() }
        val fields = mapOf("command_id" to "c-1", "device_id" to "d-1")
        val signature = CanonicalCrypto.signEd25519(fields, seed)
        val publicKeyB64 = B64.encode(CanonicalCrypto.publicKeyFromSeed(seed))
        val tampered = mapOf("command_id" to "c-2", "device_id" to "d-1")
        assertFalse(CanonicalCrypto.verifyEd25519(tampered, signature, publicKeyB64))
    }

    @Test
    fun `verify rejects a different public key`() {
        val seed = ByteArray(32) { it.toByte() }
        val otherSeed = ByteArray(32) { (it + 1).toByte() }
        val fields = mapOf("command_id" to "c-1", "device_id" to "d-1")
        val signature = CanonicalCrypto.signEd25519(fields, seed)
        val otherKeyB64 = B64.encode(CanonicalCrypto.publicKeyFromSeed(otherSeed))
        assertFalse(CanonicalCrypto.verifyEd25519(fields, signature, otherKeyB64))
    }

    @Test
    fun `verify fails closed on malformed base64`() {
        val fields = mapOf("command_id" to "c-1")
        assertFalse(CanonicalCrypto.verifyEd25519(fields, "!!!not-base64!!!", "also-not-base64"))
    }

    @Test
    fun `verify fails closed on wrong-length key and signature`() {
        val fields = mapOf("command_id" to "c-1")
        // 16-byte key and 32-byte signature: well-formed base64, wrong sizes.
        val shortKey = B64.encode(ByteArray(16))
        val shortSig = B64.encode(ByteArray(32))
        assertFalse(CanonicalCrypto.verifyEd25519(fields, shortSig, shortKey))
    }

    @Test
    fun `isValidPublicKeyB64 accepts 32 bytes and rejects the rest`() {
        assertTrue(CanonicalCrypto.isValidPublicKeyB64(B64.encode(ByteArray(32))))
        assertFalse(CanonicalCrypto.isValidPublicKeyB64(B64.encode(ByteArray(31))))
        assertFalse(CanonicalCrypto.isValidPublicKeyB64(B64.encode(ByteArray(33))))
        assertFalse(CanonicalCrypto.isValidPublicKeyB64("not base64 !!!"))
        assertFalse(CanonicalCrypto.isValidPublicKeyB64(""))
    }
}
