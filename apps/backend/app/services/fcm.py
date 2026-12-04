"""Firebase Cloud Messaging: signed remote-lock commands."""

from datetime import timedelta

import firebase_admin
from firebase_admin import credentials, messaging

from app.core.config import settings
from app.core.errors import FCMNotConfigured
from app.core.security import sign_canonical_fields

_firebase_app: firebase_admin.App | None = None


def init_firebase() -> None:
    """Initialize the Firebase app once; raises FCMNotConfigured on failure."""
    global _firebase_app
    if _firebase_app is not None:
        return
    try:
        if settings.firebase_credentials_path:
            cred = credentials.Certificate(settings.firebase_credentials_path)
            _firebase_app = firebase_admin.initialize_app(cred)
        else:
            _firebase_app = firebase_admin.initialize_app()
    except Exception as exc:
        raise FCMNotConfigured() from exc


def build_lock_command_fields(
    *,
    device_id: str,
    command_id: str,
    issued_at_ms: int,
    nonce_hex: str,
    lock_mode: str,
) -> dict[str, str]:
    """Canonical lock-command fields (all values are strings)."""
    return {
        "action": "LOCK_DEVICE_NOW",
        "command_id": command_id,
        "device_id": device_id,
        "issued_at_ms": str(issued_at_ms),
        "expires_at_ms": str(issued_at_ms + settings.lock_command_valid_ms),
        "nonce": nonce_hex,
        "lock_mode": lock_mode,
    }


def sign_lock_command(fields: dict[str, str]) -> str:
    """Ed25519 signature over the canonical lock-command fields."""
    return sign_canonical_fields(fields)


def build_fcm_message(
    *,
    fcm_token: str,
    fields: dict[str, str],
    signature: str,
) -> messaging.Message:
    """Data-only FCM message (no notification key) carrying the lock command."""
    data = {**fields, "signature_ed25519": signature}
    return messaging.Message(
        data=data,
        token=fcm_token,
        android=messaging.AndroidConfig(
            priority="high", ttl=timedelta(seconds=60)
        ),
    )


def send_lock_command(
    *,
    fcm_token: str,
    fields: dict[str, str],
    signature: str,
) -> str:
    """Send a signed lock command; returns the FCM message id."""
    init_firebase()
    msg = build_fcm_message(fcm_token=fcm_token, fields=fields, signature=signature)
    return messaging.send(msg)
