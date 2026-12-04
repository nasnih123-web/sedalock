"""At-rest protection for voiceprint centroids.

A voiceprint centroid is a biometric template. Postgres itself gives us
TLS in transit (when configured) and disk/filesystem encryption only if
the deployment enables it (LUKS / cloud disk encryption) -- the app
cannot assume either. This module adds an application layer:

- When ``SEDALOCK_VOICEPRINT_ENCRYPTION_KEY_B64`` (base64 of 32 random
  bytes) is configured, new voiceprints store ONLY a Fernet ciphertext
  in ``voiceprints.centroid_encrypted`` and the plaintext column is NULL.
  Reads decrypt transparently; a missing/undecryptable key fails closed
  (503) instead of silently falling back to a wrong template.
- When no key is configured, centroids are stored exactly as before
  (plaintext vector/JSON) and a warning is logged once per process.
  This is the current deployment state: encryption at rest for
  centroids is NOT active until the operator sets the key. Deployments
  must therefore ALSO rely on Postgres disk encryption / access limits
  (see the R1 report); this module does not claim otherwise.

Key management: the key lives ONLY in the environment (never in the
repo, never in the database). Rotate by setting a new key and asking
users to re-enroll -- ciphertexts under the old key become unreadable
by design (fail closed, re-enrollment required).
"""

import base64
import json
import logging

from cryptography.fernet import Fernet, InvalidToken

from app.core.config import settings

logger = logging.getLogger(__name__)

_plaintext_warning_logged = False


def _fernet() -> Fernet | None:
    """Fernet instance from settings, or None when no key is configured."""
    key_b64 = settings.voiceprint_encryption_key_b64
    if not key_b64:
        return None
    try:
        raw = base64.b64decode(key_b64, validate=True)
    except Exception as exc:
        raise ValueError(
            "voiceprint_encryption_key_b64 is not valid base64"
        ) from exc
    if len(raw) != 32:
        raise ValueError(
            "voiceprint_encryption_key_b64 must decode to 32 bytes"
        )
    return Fernet(base64.urlsafe_b64encode(raw))


def centroid_encryption_enabled() -> bool:
    return bool(settings.voiceprint_encryption_key_b64)


def encrypt_centroid(centroid: list[float]) -> str | None:
    """Encrypt a centroid; returns None when no key is configured.

    None means "store plaintext" (legacy mode), NOT "store nothing".
    """
    global _plaintext_warning_logged
    fernet = _fernet()
    if fernet is None:
        if not _plaintext_warning_logged:
            logger.warning(
                "No voiceprint encryption key configured; centroids are "
                "stored unencrypted. Set "
                "SEDALOCK_VOICEPRINT_ENCRYPTION_KEY_B64 to enable "
                "at-rest encryption."
            )
            _plaintext_warning_logged = True
        return None
    payload = json.dumps([float(x) for x in centroid]).encode("utf-8")
    return fernet.encrypt(payload).decode("ascii")


def decrypt_centroid(token: str) -> list[float]:
    """Decrypt a stored centroid ciphertext.

    Raises ValueError when no key is configured or the ciphertext does
    not decrypt under the configured key (wrong/rotated key).
    """
    fernet = _fernet()
    if fernet is None:
        raise ValueError(
            "stored voiceprint is encrypted but no voiceprint "
            "encryption key is configured"
        )
    try:
        raw = fernet.decrypt(token.encode("ascii"))
    except InvalidToken as exc:
        raise ValueError(
            "stored voiceprint ciphertext cannot be decrypted with "
            "the configured key (key rotated or data corrupted)"
        ) from exc
    values = json.loads(raw.decode("utf-8"))
    return [float(x) for x in values]


def store_voiceprint_centroid(voiceprint, centroid: list[float]) -> None:
    """Store a centroid on a Voiceprint ORM object, encrypted if enabled."""
    token = encrypt_centroid(centroid)
    if token is None:
        voiceprint.centroid_embedding = [float(x) for x in centroid]
        voiceprint.centroid_encrypted = None
    else:
        voiceprint.centroid_embedding = None
        voiceprint.centroid_encrypted = token


def read_voiceprint_centroid(voiceprint) -> list[float]:
    """Read a centroid from a Voiceprint ORM object (decrypting if needed).

    Raises ValueError when the row holds no usable centroid (encrypted
    without a key, undecryptable, or empty).
    """
    encrypted = getattr(voiceprint, "centroid_encrypted", None)
    if encrypted:
        return decrypt_centroid(encrypted)
    plain = getattr(voiceprint, "centroid_embedding", None)
    if plain is None:
        raise ValueError("voiceprint has no stored centroid")
    return [float(x) for x in plain]
