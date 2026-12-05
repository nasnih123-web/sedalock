"""Firebase Cloud Messaging: signed remote-lock commands."""

import asyncio
import logging
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta

import firebase_admin
from firebase_admin import credentials, messaging

from app.core.config import settings
from app.core.errors import FCMNotConfigured
from app.core.security import sign_canonical_fields

logger = logging.getLogger(__name__)

_firebase_app: firebase_admin.App | None = None

# firebase_admin.messaging.send is synchronous HTTP: it must never run
# on the event loop. All FCM sends go through this BOUNDED pool —
# never asyncio.to_thread (which uses the default, effectively
# unbounded executor) and never a fresh thread per send. Two workers
# are enough: lock dispatches are rare and sequential in practice, and
# a second worker only covers a send that is already in flight.
_FCM_MAX_WORKERS = 2
_fcm_executor = ThreadPoolExecutor(
    max_workers=_FCM_MAX_WORKERS, thread_name_prefix="sedalock-fcm"
)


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
    """Send a signed lock command; returns the FCM message id.

    Synchronous (firebase_admin is blocking HTTP). Async callers MUST
    use send_lock_command_async instead so the event loop is never
    blocked; this sync form stays for sync callers and tests.
    """
    init_firebase()
    msg = build_fcm_message(fcm_token=fcm_token, fields=fields, signature=signature)
    return messaging.send(msg)


async def send_lock_command_async(
    *,
    fcm_token: str,
    fields: dict[str, str],
    signature: str,
) -> str:
    """Non-blocking send: the synchronous firebase_admin call runs in
    the bounded FCM executor, off the event loop.

    Delivery semantics are unchanged: the returned message id is still
    awaited (the lock command must actually be sent before the
    LOCK_DISPATCHED event is logged), and a send failure still raises
    exactly as before — it just no longer blocks the loop while the
    HTTPS request is in flight.
    """
    loop = asyncio.get_running_loop()
    message_id = await loop.run_in_executor(
        _fcm_executor,
        lambda: send_lock_command(
            fcm_token=fcm_token, fields=fields, signature=signature
        ),
    )
    logger.debug("FCM lock command sent: message_id=%s", message_id)
    return message_id
