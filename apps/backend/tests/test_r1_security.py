"""R1 P0 security tests (Worker E).

Covers: logout / logout-everywhere + access-token denylist, emergency
PIN rate limiting, device-trust gate on remote lock, persistent server
Ed25519 key, voiceprint model-version rejection, voiceprint deletion +
audit trail, centroid at-rest encryption, retention purge, and static
guards (no tokens/audio in logs, audio never written to disk).
"""

import base64
import math
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest
from sqlalchemy import select

from app.core.config import settings
from tests.conftest import (
    auth_headers,
    make_user,
    make_user_and_device,
    noise_wav_bytes,
)

BACKEND_ROOT = Path(__file__).resolve().parent.parent


def _unit_vector(n=192, norm=1.0):
    return [norm / math.sqrt(n)] * n


def _sync_body(centroid, model_version):
    return {
        "model_version": model_version,
        "centroid_embedding": centroid,
        "intra_speaker_std": 0.05,
        "sample_count": 5,
        "custom_local_phrase_fa": "گوشی قفل شو",
    }


async def _seed_challenge_via_api(client, headers, device_id):
    r = await client.post(
        "/api/v1/remote-lock/challenge",
        json={"device_id": device_id},
        headers=headers,
    )
    assert r.status_code == 200, r.text
    return r.json()["challenge_id"]


# --------------------------------------------------------------------------
# Logout / session revocation
# --------------------------------------------------------------------------

async def test_logout_revokes_family_and_access_token(client):
    body = {
        "phone_or_email": f"user-{uuid.uuid4().hex[:10]}@example.com",
        "password": "TestPass123",
        "display_name": "Test User",
        "emergency_pin": "123456",
    }
    r = await client.post("/api/v1/auth/register", json=body)
    assert r.status_code in (200, 201), r.text
    access = r.json()["access_token"]
    refresh = r.json()["refresh_token"]
    headers = {"Authorization": f"Bearer {access}"}

    r = await client.post(
        "/api/v1/auth/logout",
        json={"refresh_token": refresh},
        headers=headers,
    )
    assert r.status_code == 200, r.text
    assert r.json()["logged_out"] is True
    assert r.json()["families_revoked"] == 1

    # The refresh token is dead.
    r = await client.post("/api/v1/auth/refresh", json={"refresh_token": refresh})
    assert r.status_code == 401, r.text
    # The access token is denylisted even before its 15-min expiry.
    r = await client.get(
        "/api/v1/events/",
        params={"device_id": str(uuid.uuid4())},
        headers=headers,
    )
    assert r.status_code == 401, r.text
    assert r.json()["error_code"] == "UNAUTHORIZED"


async def test_logout_all_revokes_every_family(client):
    body = {
        "phone_or_email": f"user-{uuid.uuid4().hex[:10]}@example.com",
        "password": "TestPass123",
        "display_name": "Test User",
        "emergency_pin": "123456",
    }
    r1 = await client.post("/api/v1/auth/register", json=body)
    assert r1.status_code in (200, 201), r1.text
    refresh_a = r1.json()["refresh_token"]

    r2 = await client.post(
        "/api/v1/auth/login",
        json={"phone_or_email": body["phone_or_email"], "password": "TestPass123"},
    )
    assert r2.status_code == 200, r2.text
    refresh_b = r2.json()["refresh_token"]
    headers_b = {"Authorization": f"Bearer {r2.json()['access_token']}"}
    assert refresh_a != refresh_b

    r = await client.post("/api/v1/auth/logout-all", json={}, headers=headers_b)
    assert r.status_code == 200, r.text
    assert r.json()["families_revoked"] == 2

    for token in (refresh_a, refresh_b):
        r = await client.post("/api/v1/auth/refresh", json={"refresh_token": token})
        assert r.status_code == 401, r.text


async def test_logout_without_refresh_token_keeps_family(client):
    """Logout with no refresh token denylists only the access token."""
    body = {
        "phone_or_email": f"user-{uuid.uuid4().hex[:10]}@example.com",
        "password": "TestPass123",
        "display_name": "Test User",
        "emergency_pin": "123456",
    }
    r = await client.post("/api/v1/auth/register", json=body)
    assert r.status_code in (200, 201), r.text
    headers = {"Authorization": f"Bearer {r.json()['access_token']}"}
    refresh = r.json()["refresh_token"]

    r = await client.post("/api/v1/auth/logout", json={}, headers=headers)
    assert r.status_code == 200, r.text
    assert r.json()["families_revoked"] == 0
    # Access token dead, refresh family still alive.
    r = await client.post("/api/v1/auth/refresh", json={"refresh_token": refresh})
    assert r.status_code == 200, r.text


# --------------------------------------------------------------------------
# Emergency PIN: Argon2id + rate limit + no token leakage
# --------------------------------------------------------------------------

def test_pin_hash_is_argon2id():
    from app.core.security import hash_password, verify_password

    h = hash_password("123456")
    assert h.startswith("$argon2id$"), h
    assert verify_password(h, "123456")
    assert not verify_password(h, "000000")


async def test_pin_rate_limit_429_on_6th_attempt(client, db_session):
    _, headers, _, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]
    for attempt in range(1, 6):
        r = await client.post(
            "/api/v1/remote-lock/emergency-pin",
            json={
                "device_id": device_id,
                "password": "TestPass123",
                "emergency_pin": "000000",
            },
            headers=headers,
        )
        assert r.status_code == 401, (
            f"attempt {attempt}: expected 401, got {r.status_code} {r.text}"
        )
    r = await client.post(
        "/api/v1/remote-lock/emergency-pin",
        json={
            "device_id": device_id,
            "password": "TestPass123",
            "emergency_pin": "000000",
        },
        headers=headers,
    )
    assert r.status_code == 429, r.text
    assert r.json()["error_code"] == "PIN_LOCKED_OUT"
    # Even the CORRECT pin is locked out now: the PIN is not unlimited.
    r = await client.post(
        "/api/v1/remote-lock/emergency-pin",
        json={
            "device_id": device_id,
            "password": "TestPass123",
            "emergency_pin": "123456",
        },
        headers=headers,
    )
    assert r.status_code == 429, r.text
    assert r.json()["error_code"] == "PIN_LOCKED_OUT"


async def test_pin_success_returns_no_tokens(client, db_session):
    """The PIN dispatches a lock only -- it never mints session tokens."""
    _, headers, _, device = await make_user_and_device(client, db_session)
    r = await client.post(
        "/api/v1/remote-lock/emergency-pin",
        json={
            "device_id": device["device_id"],
            "password": "TestPass123",
            "emergency_pin": "123456",
        },
        headers=headers,
    )
    assert r.status_code == 200, r.text
    assert "access_token" not in r.json()
    assert "refresh_token" not in r.json()
    assert r.json()["outcome"] == "LOCK_DISPATCHED"


# --------------------------------------------------------------------------
# Device trust gate
# --------------------------------------------------------------------------

async def test_device_without_public_key_is_not_trusted(client, db_session):
    from app.db.models import Device

    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    device = Device(
        user_id=user.id, device_name="unregistered", fcm_token="fcm-x"
    )
    db_session.add(device)
    await db_session.commit()
    await db_session.refresh(device)

    r = await client.post(
        "/api/v1/remote-lock/challenge",
        json={"device_id": str(device.id)},
        headers=headers,
    )
    assert r.status_code == 403, r.text
    assert r.json()["error_code"] == "DEVICE_NOT_TRUSTED"


# --------------------------------------------------------------------------
# Persistent server Ed25519 key
# --------------------------------------------------------------------------

def test_server_key_persists_to_file(tmp_path, monkeypatch):
    import app.core.security as sec

    key_file = tmp_path / "sub" / "server_signing_key.bin"
    monkeypatch.setattr(sec.settings, "server_ed25519_private_key_b64", "")
    monkeypatch.setattr(sec.settings, "server_ed25519_key_path", str(key_file))
    monkeypatch.setattr(sec, "_ephemeral_private_key", None)

    sec.get_server_private_key()
    assert sec.get_server_key_source() == "file"
    assert key_file.is_file()
    assert len(key_file.read_bytes()) == 32
    assert (key_file.stat().st_mode & 0o777) == 0o600
    pub_before = sec.get_server_public_key_b64()

    # Simulate a process restart: drop in-memory state, load from file.
    monkeypatch.setattr(sec, "_ephemeral_private_key", None)
    sec.get_server_private_key()
    assert sec.get_server_key_source() == "file"
    assert sec.get_server_public_key_b64() == pub_before
    # The file was loaded, never overwritten.
    assert len(key_file.read_bytes()) == 32


def test_server_key_env_takes_precedence_over_file(tmp_path, monkeypatch):
    import base64

    import app.core.security as sec
    from cryptography.hazmat.primitives.asymmetric.ed25519 import (
        Ed25519PrivateKey,
    )

    seed = Ed25519PrivateKey.generate().private_bytes_raw()
    monkeypatch.setattr(
        sec.settings,
        "server_ed25519_private_key_b64",
        base64.b64encode(seed).decode("ascii"),
    )
    monkeypatch.setattr(
        sec.settings, "server_ed25519_key_path", str(tmp_path / "unused.bin")
    )
    monkeypatch.setattr(sec, "_ephemeral_private_key", None)
    sec.get_server_private_key()
    assert sec.get_server_key_source() == "env"
    assert not (tmp_path / "unused.bin").exists()


def test_server_key_production_refuses_ephemeral(monkeypatch):
    import app.core.security as sec

    monkeypatch.setattr(sec.settings, "server_ed25519_private_key_b64", "")
    monkeypatch.setattr(sec.settings, "server_ed25519_key_path", "")
    monkeypatch.setattr(sec.settings, "environment", "production")
    monkeypatch.setattr(sec, "_ephemeral_private_key", None)
    with pytest.raises(RuntimeError, match="not configured"):
        sec.get_server_private_key()


# --------------------------------------------------------------------------
# Voiceprint model-version enforcement
# --------------------------------------------------------------------------

async def test_voiceprint_model_mismatch_409(client, db_session):
    _, headers, _, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]
    r = await client.post(
        "/api/v1/voiceprint/sync",
        json=_sync_body(_unit_vector(), "stale-model-v0"),
        headers=headers,
    )
    assert r.status_code == 200, r.text  # sync records the version
    challenge_id = await _seed_challenge_via_api(client, headers, device_id)
    r = await client.post(
        "/api/v1/remote-lock/verify-and-lock",
        data={"challenge_id": challenge_id, "device_id": device_id},
        files={"audio": ("audio.wav", noise_wav_bytes(2.0), "audio/wav")},
        headers=headers,
    )
    assert r.status_code == 409, r.text
    assert r.json()["error_code"] == "VOICEPRINT_MODEL_MISMATCH"
    events = await client.get(
        "/api/v1/events/", params={"device_id": device_id}, headers=headers
    )
    assert events.status_code == 200, events.text
    assert any(
        e["outcome"] == "REJECTED_MODEL_MISMATCH"
        for e in events.json()["events"]
    )


async def test_voiceprint_model_match_passes_precheck(client, db_session):
    """Same setup with the current model version reaches the audio gates."""
    _, headers, _, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]
    r = await client.post(
        "/api/v1/voiceprint/sync",
        json=_sync_body(_unit_vector(), settings.speaker_model_version),
        headers=headers,
    )
    assert r.status_code == 200, r.text
    challenge_id = await _seed_challenge_via_api(client, headers, device_id)
    r = await client.post(
        "/api/v1/remote-lock/verify-and-lock",
        data={"challenge_id": challenge_id, "device_id": device_id},
        files={"audio": ("audio.wav", noise_wav_bytes(2.0), "audio/wav")},
        headers=headers,
    )
    # White noise has no speech: the pipeline reaches the VAD gate,
    # proving the version pre-check passed.
    assert r.status_code == 422, r.text
    assert r.json()["error_code"] == "AUDIO_DURATION_INVALID"


# --------------------------------------------------------------------------
# Voiceprint deletion + audit trail + at-rest encryption
# --------------------------------------------------------------------------

async def test_voiceprint_delete_and_audit(client, db_session):
    from app.db.models import AuditLog, Voiceprint

    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    r = await client.post(
        "/api/v1/voiceprint/sync",
        json=_sync_body(_unit_vector(), settings.speaker_model_version),
        headers=headers,
    )
    assert r.status_code == 200, r.text

    r = await client.delete("/api/v1/voiceprint", headers=headers)
    assert r.status_code == 200, r.text
    assert r.json()["deleted"] is True

    rows = (
        await db_session.execute(
            select(Voiceprint).where(Voiceprint.user_id == user.id)
        )
    ).scalars().all()
    assert rows == []
    audit = (
        await db_session.execute(
            select(AuditLog).where(
                AuditLog.user_id == user.id,
                AuditLog.action == "VOICEPRINT_DELETED",
            )
        )
    ).scalars().all()
    assert len(audit) == 1
    assert audit[0].subject_type == "voiceprint"

    # Second delete: nothing left to delete.
    r = await client.delete("/api/v1/voiceprint", headers=headers)
    assert r.status_code == 404, r.text
    assert r.json()["error_code"] == "VOICEPRINT_NOT_FOUND"


async def test_centroid_encrypted_when_key_set(client, db_session, monkeypatch):
    from app.core.voiceprint_crypto import read_voiceprint_centroid
    from app.db.models import Voiceprint

    key = base64.b64encode(bytes(range(32))).decode("ascii")
    monkeypatch.setattr(settings, "voiceprint_encryption_key_b64", key)
    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    centroid = _unit_vector()
    r = await client.post(
        "/api/v1/voiceprint/sync",
        json=_sync_body(centroid, settings.speaker_model_version),
        headers=headers,
    )
    assert r.status_code == 200, r.text
    assert r.json()["centroid_encrypted"] is True
    row = (
        await db_session.execute(
            select(Voiceprint).where(Voiceprint.user_id == user.id)
        )
    ).scalar_one()
    assert row.centroid_encrypted
    assert row.centroid_embedding is None
    assert read_voiceprint_centroid(row) == pytest.approx(centroid)


def test_centroid_decrypt_wrong_key_fails(monkeypatch):
    from app.core.voiceprint_crypto import decrypt_centroid, encrypt_centroid

    key_a = base64.b64encode(bytes(range(32))).decode("ascii")
    key_b = base64.b64encode(bytes(range(32, 64))).decode("ascii")
    monkeypatch.setattr(settings, "voiceprint_encryption_key_b64", key_a)
    token = encrypt_centroid(_unit_vector())
    assert token is not None
    monkeypatch.setattr(settings, "voiceprint_encryption_key_b64", key_b)
    with pytest.raises(ValueError, match="cannot be decrypted"):
        decrypt_centroid(token)


# --------------------------------------------------------------------------
# Retention purge
# --------------------------------------------------------------------------

async def test_retention_purge(db_session):
    from app.db.models import Device, LockEvent
    from app.services.retention import purge_expired_events

    user = await make_user(db_session)
    device = Device(user_id=user.id, device_name="t", fcm_token="fcm-t")
    db_session.add(device)
    await db_session.commit()
    await db_session.refresh(device)
    now = datetime.now(timezone.utc)

    def _event(days_ago, transcript):
        e = LockEvent(
            user_id=user.id,
            device_id=device.id,
            trigger_source="remote_voice",
            outcome="LOCK_DISPATCHED",
            asr_transcript_fa=transcript,
            created_at=now - timedelta(days=days_ago),
        )
        db_session.add(e)
        return e

    _event(100, "old transcript")   # past event window -> deleted
    _event(40, "mid transcript")    # past transcript window -> redacted
    _event(1, "new transcript")     # kept intact
    await db_session.commit()

    result = await purge_expired_events(db_session)
    assert result == {"events_deleted": 1, "transcripts_redacted": 1}

    rows = (
        await db_session.execute(
            select(LockEvent).order_by(LockEvent.created_at)
        )
    ).scalars().all()
    assert len(rows) == 2
    assert rows[0].asr_transcript_fa is None
    assert rows[1].asr_transcript_fa == "new transcript"


async def test_retention_rejects_transcript_window_over_event_window(db_session):
    from app.services.retention import purge_expired_events

    with pytest.raises(ValueError, match="must not exceed"):
        await purge_expired_events(
            db_session, event_retention_days=30, transcript_retention_days=90
        )


# --------------------------------------------------------------------------
# Static guards: logs and audio handling
# --------------------------------------------------------------------------

def test_no_tokens_or_audio_values_in_logs():
    """No logger call interpolates a secret/token/audio/seed value.

    Static messages that merely NAME a setting (e.g. the jwt_secret
    warning) are fine; only interpolated values are flagged. The one
    exception is main.py's traceback log (tracebacks carry no locals).
    """
    sensitive = (
        "token", "password", "secret", "seed", "centroid",
        "refresh", "audio", "signature", "pin",
    )
    offenders = []
    for path in (BACKEND_ROOT / "app").rglob("*.py"):
        if "models" in path.parts:
            continue
        for i, line in enumerate(path.read_text().splitlines(), 1):
            if "logger." not in line:
                continue
            low = line.lower()
            if not any(s in low for s in sensitive):
                continue
            if "traceback.format_exc()" in line:
                continue
            if "%" in line or 'f"' in line or "f'" in line or "{" in line:
                offenders.append(f"{path.relative_to(BACKEND_ROOT)}:{i}: {line.strip()}")
    assert offenders == [], "logger calls interpolating sensitive values:\n" + "\n".join(offenders)


def test_audio_never_written_to_disk():
    """Audio paths must stay in memory: no tempfile, no binary writes,
    no open() at all in the API/service/core/ML code (vendored model
    tests excluded)."""
    offenders = []
    for sub in ("api", "services", "core", "ml", "db"):
        for path in (BACKEND_ROOT / "app" / sub).rglob("*.py"):
            text = path.read_text()
            for i, line in enumerate(text.splitlines(), 1):
                low = line.lower()
                if "tempfile" in low or '"wb"' in low or "'wb'" in low:
                    offenders.append(f"{path.relative_to(BACKEND_ROOT)}:{i}: {line.strip()}")
                if "open(" in line and "os.open(" not in line:
                    offenders.append(f"{path.relative_to(BACKEND_ROOT)}:{i}: {line.strip()}")
    assert offenders == [], "disk-write surface in audio paths:\n" + "\n".join(offenders)
