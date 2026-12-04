"""Emergency-PIN tests: dispatch, wrong PIN, and use during a lockout."""

from app.core.security import verify_canonical_signature
from tests.conftest import make_user_and_device, noise_wav_bytes


async def test_emergency_pin_dispatches_signed_lock(client, db_session, fcm_sent):
    _, headers, _, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]
    server_pub = device["server_public_key_ed25519"]

    r = await client.post(
        "/api/v1/remote-lock/emergency-pin",
        json={
            "device_id": device_id,
            "password": "TestPass123",
            "emergency_pin": "123456",
        },
        headers=headers,
    )
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["outcome"] == "LOCK_DISPATCHED"
    assert data["device_id"] == device_id
    assert data["command_id"]
    assert data["event_id"]
    assert data["issued_at_ms"]

    assert len(fcm_sent) == 1, f"expected exactly 1 FCM message, got {len(fcm_sent)}"
    msg = fcm_sent[0]
    fields = {k: v for k, v in msg.data.items() if k != "signature_ed25519"}
    assert fields["action"] == "LOCK_DEVICE_NOW"
    assert fields["device_id"] == device_id
    assert fields["command_id"] == data["command_id"]
    assert fields["issued_at_ms"] == str(data["issued_at_ms"])
    assert verify_canonical_signature(
        fields, msg.data["signature_ed25519"], server_pub
    ), "FCM lock-command signature does not verify against the server public key"


async def test_emergency_pin_wrong_pin_401(client, db_session):
    _, headers, _, device = await make_user_and_device(client, db_session)
    r = await client.post(
        "/api/v1/remote-lock/emergency-pin",
        json={
            "device_id": device["device_id"],
            "password": "TestPass123",
            "emergency_pin": "000000",
        },
        headers=headers,
    )
    assert r.status_code == 401, r.text


async def test_emergency_pin_wrong_password_401(client, db_session):
    _, headers, _, device = await make_user_and_device(client, db_session)
    r = await client.post(
        "/api/v1/remote-lock/emergency-pin",
        json={
            "device_id": device["device_id"],
            "password": "WrongPass123",
            "emergency_pin": "123456",
        },
        headers=headers,
    )
    assert r.status_code == 401, r.text


async def test_emergency_pin_works_during_lockout(client, db_session, fake_redis):
    """The PIN stays usable while the device is in a voice-lock lockout.

    The lockout is real: it is set in Redis first, and a verify-and-lock
    attempt during it is 429 LOCKOUT_ACTIVE before the PIN is tried.
    """
    _, headers, _, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]

    await fake_redis.set(f"lockout:{device_id}", "1", ex=300)

    # Prove the lockout is active on the voice path (challenge is consumed
    # first, then the rate-limit check rejects with 429).
    r_ch = await client.post(
        "/api/v1/remote-lock/challenge",
        json={"device_id": device_id},
        headers=headers,
    )
    assert r_ch.status_code == 200, r_ch.text
    r_v = await client.post(
        "/api/v1/remote-lock/verify-and-lock",
        data={"challenge_id": r_ch.json()["challenge_id"], "device_id": device_id},
        files={"audio": ("audio.wav", noise_wav_bytes(2.0), "audio/wav")},
        headers=headers,
    )
    assert r_v.status_code == 429, r_v.text
    assert r_v.json()["error_code"] == "LOCKOUT_ACTIVE"

    # The emergency PIN still dispatches a lock.
    r = await client.post(
        "/api/v1/remote-lock/emergency-pin",
        json={
            "device_id": device_id,
            "password": "TestPass123",
            "emergency_pin": "123456",
        },
        headers=headers,
    )
    assert r.status_code == 200, r.text
    assert r.json()["outcome"] == "LOCK_DISPATCHED"
