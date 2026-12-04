// SedaLock — canonical Ed25519 signing / verification (FCM lock commands + lock-ack).
//
// UNCOMPILED HERE: this VM has no Android SDK, no Java and no Kotlin compiler.
// This file has never been compiled. The first Gradle build on a machine with
// the Android SDK is the verification gate for every file in this module.
//
// Server contract (verified against the backend, do not change unilaterally):
//   canonical_string(fields) = "\n".join(f"{k}={v}" for k,v in sorted(fields.items()))
//   UTF-8 bytes, Ed25519, signature base64-encoded.
//   Backend: apps/backend/app/core/security.py
//            (sign_canonical_fields / verify_canonical_signature) and
//            apps/backend/app/services/fcm.py (lock command) and
//            apps/backend/app/api/devices.py (lock-ack).
//
// HMAC CONTRACT FACT (verified by grep over apps/backend/app/): the server
// sends NO HMAC in the FCM message — only the Ed25519 signature. This file
// therefore implements Ed25519 + TTL + action + device_id + nonce-freshness
// checks ONLY. Do NOT invent an HMAC check.
//
// Why BouncyCastle: java.security Ed25519 needs API 33, minSdk is 24, so the
// lightweight BouncyCastle API (no provider registration) is used for both
// verify (server key) and sign (device key).
//
// Why the B64 helper below: android.util.Base64 is the Android-safe choice,
// but java.util.Base64 is what makes the sign/verify unit test runnable on a
// plain JVM (android.util.Base64 is a stub that throws there). The helper
// probes for java.util.Base64 once via Class.forName and falls back to
// android.util.Base64 on API 24/25, where java.util.Base64 does not exist.
// Both sides emit standard padded base64 with no line wraps, matching
// Python's base64.b64encode / b64decode exactly. Never emit unpadded base64:
// the server's b64decode rejects it.
package ir.sedalock.app.fcm

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/** Small base64 facade: JVM-safe for unit tests, API-24-safe on device. */
internal object B64 {
    private val useJavaBase64: Boolean by lazy {
        try {
            Class.forName("java.util.Base64")
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }

    /** Standard padded base64, no line wraps. */
    fun encode(bytes: ByteArray): String =
        if (useJavaBase64) {
            java.util.Base64.getEncoder().encodeToString(bytes)
        } else {
            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        }

    /** Returns null (never throws) on malformed input. */
    fun decodeOrNull(value: String): ByteArray? =
        try {
            if (useJavaBase64) {
                java.util.Base64.getDecoder().decode(value)
            } else {
                android.util.Base64.decode(value, android.util.Base64.NO_WRAP)
            }
        } catch (_: IllegalArgumentException) {
            null
        }
}

object CanonicalCrypto {
    /**
     * Canonical string: keys sorted ascending, "k=v" lines joined with "\n".
     * Must match Python `"\\n".join(f"{k}={v}" for k, v in sorted(fields.items()))`
     * exactly. All field keys in this protocol are ASCII, so Kotlin's natural
     * String ordering and Python's agree.
     */
    fun canonicalString(fields: Map<String, String>): String =
        fields.entries
            .sortedBy { it.key }
            .joinToString("\n") { "${it.key}=${it.value}" }

    /**
     * Verify an Ed25519 signature over the canonical string of [fields].
     * Fail-closed: ANY problem (bad base64, wrong key/signature length,
     * verification failure, any exception) returns false. Never throws.
     */
    fun verifyEd25519(fields: Map<String, String>, signatureB64: String, publicKeyB64: String): Boolean {
        return try {
            val publicKeyBytes = B64.decodeOrNull(publicKeyB64) ?: return false
            val signatureBytes = B64.decodeOrNull(signatureB64) ?: return false
            if (publicKeyBytes.size != 32 || signatureBytes.size != 64) return false
            val params = Ed25519PublicKeyParameters(publicKeyBytes, 0)
            val signer = Ed25519Signer()
            signer.init(false, params)
            val message = canonicalString(fields).toByteArray(Charsets.UTF_8)
            signer.update(message, 0, message.size)
            signer.verifySignature(signatureBytes)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Sign the canonical string of [fields] with a 32-byte Ed25519 seed
     * (the device private key). Returns the base64 signature.
     * Throws IllegalArgumentException on a malformed seed — callers must
     * convert that into a Persian user-facing error, never a raw stack trace.
     */
    fun signEd25519(fields: Map<String, String>, privateKeySeed: ByteArray): String {
        require(privateKeySeed.size == 32) { "Ed25519 seed must be exactly 32 bytes" }
        val params = Ed25519PrivateKeyParameters(privateKeySeed, 0)
        val signer = Ed25519Signer()
        signer.init(true, params)
        val message = canonicalString(fields).toByteArray(Charsets.UTF_8)
        signer.update(message, 0, message.size)
        return B64.encode(signer.generateSignature())
    }

    /** Derive the 32-byte Ed25519 public key (raw bytes) from a 32-byte seed. */
    fun publicKeyFromSeed(privateKeySeed: ByteArray): ByteArray {
        require(privateKeySeed.size == 32) { "Ed25519 seed must be exactly 32 bytes" }
        return Ed25519PrivateKeyParameters(privateKeySeed, 0).generatePublicKey().encoded
    }

    /** True only if [publicKeyB64] decodes to exactly 32 bytes. */
    fun isValidPublicKeyB64(publicKeyB64: String): Boolean =
        B64.decodeOrNull(publicKeyB64)?.size == 32

    /**
     * Pure TTL check for a remote lock command. Mirrors the server:
     * expires_at_ms = issued_at_ms + 90000 (settings.lock_command_valid_ms).
     * Accepts nowMs in [issued_at_ms - 5000, expires_at_ms] (5 s clock skew
     * allowed only on the issued side) and requires the server-declared
     * window to be positive and at most 90000 ms. Extracted as a pure
     * function so it is unit-testable on the JVM without Android.
     */
    fun isCommandFresh(issuedAtMs: Long, expiresAtMs: Long, nowMs: Long): Boolean {
        val windowMs = expiresAtMs - issuedAtMs
        if (windowMs <= 0 || windowMs > 90_000) return false
        if (nowMs < issuedAtMs - 5_000) return false
        if (nowMs > expiresAtMs) return false
        return true
    }
}
