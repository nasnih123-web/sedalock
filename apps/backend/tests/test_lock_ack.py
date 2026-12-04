"""Lock-ack tests: device Ed25519 signature auth (no Bearer token)."""

import base64
import time
import uuid
from datetime import datetime, timezone

from app.core.security import canonical_string
from tests.conftest import make_user_and_device


def _sign_ack(priv, command_id, device_id, locked_at_ms, lock_method):
    fields = {
        "command_id": command_id,
        "device_id": str(device_id),
        "locked_at_epoch_ms": str(locked_at_ms),
        "lock_method_used": lock_method,
    }
    message = canonical_string(fields).encode("utf-8")
    return base64.b64encode(priv.sign(message)).decode("ascii")


async def _seed_dispatched_event(db_session, user_id, device_id):
    from uuid import UUID

    from app.db.models import LockEvent

    event = LockEvent(
        user_id=user_id,
        device_id=UUID(device_id) if isinstance(device_id, str) else device_id,
        trigger_source="remote_voice",
        outcome="LOCK_DISPATCHED",
        created_at=datetime.now(timezone.utc),
    )
    db_session.add(event)
    await db_session.commit()
    await db_session.refresh(event)
    return event


async def test_lock_ack_success_flips_event(client, db_session):
    user, headers, priv, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]
    event = await _seed_dispatched_event(db_session, user.id, device_id)

    command_id = uuid.uuid4().hex
    locked_at_ms = int(time.time() * 1000)
    signature = _sign_ack(priv, command_id, device_id, locked_at_ms, "device_admin")

    # No Bearer header: lock-ack uses device-signature auth only.
    r = await client.post(
        f"/api/v1/devices/{device_id}/lock-ack",
        json={
            "command_id": command_id,
            "locked_at_epoch_ms": locked_at_ms,
            "lock_method_used": "device_admin",
            "signature_ed25519": signature,
        },
    )
    assert r.status_code == 200, r.text
    assert r.json()["outcome"] == "LOCK_ACKED"
    assert r.json()["command_id"] == command_id

    # Re-read the row: this session's identity map still holds the
    # pre-ack state, so refresh the instance instead of trusting it.
    await db_session.refresh(event)
    assert event.outcome == "LOCK_ACKED"


async def test_lock_ack_tampered_signature_401(client, db_session):
    user, headers, priv, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]
    await _seed_dispatched_event(db_session, user.id, device_id)

    command_id = uuid.uuid4().hex
    locked_at_ms = int(time.time() * 1000)
    signature = _sign_ack(priv, command_id, device_id, locked_at_ms, "device_admin")

    # Sign a DIFFERENT command_id than the one submitted.
    other_sig = _sign_ack(priv, uuid.uuid4().hex, device_id, locked_at_ms, "device_admin")
    r = await client.post(
        f"/api/v1/devices/{device_id}/lock-ack",
        json={
            "command_id": command_id,
            "locked_at_epoch_ms": locked_at_ms,
            "lock_method_used": "device_admin",
            "signature_ed25519": other_sig,
        },
    )
    assert r.status_code == 401, r.text
    assert r.json()["error_code"] == "INVALID_DEVICE_SIGNATURE"

    # Corrupted signature bytes must also fail.
    bad_sig = base64.b64encode(b"\x00" * 64).decode("ascii")
    r = await client.post(
        f"/api/v1/devices/{device_id}/lock-ack",
        json={
            "command_id": command_id,
            "locked_at_epoch_ms": locked_at_ms,
            "lock_method_used": "device_admin",
            "signature_ed25519": bad_sig,
        },
    )
    assert r.status_code == 401, r.text
    assert r.json()["error_code"] == "INVALID_DEVICE_SIGNATURE"


async def test_lock_ack_no_event_404(client, db_session):
    _, _, priv, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]

    command_id = uuid.uuid4().hex
    locked_at_ms = int(time.time() * 1000)
    signature = _sign_ack(priv, command_id, device_id, locked_at_ms, "device_admin")
    r = await client.post(
        f"/api/v1/devices/{device_id}/lock-ack",
        json={
            "command_id": command_id,
            "locked_at_epoch_ms": locked_at_ms,
            "lock_method_used": "device_admin",
            "signature_ed25519": signature,
        },
    )
    assert r.status_code == 404, r.text
    assert r.json()["error_code"] == "EVENT_NOT_FOUND"
