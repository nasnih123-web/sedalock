"""Device tests: register / upsert / settings PATCH / ownership."""

import uuid

from tests.conftest import (
    auth_headers,
    device_keypair,
    make_user,
    make_user_and_device,
    register_device,
)


async def test_register_returns_server_key(client, db_session):
    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    _, pub_b64 = device_keypair()
    r = await client.post(
        "/api/v1/devices/register",
        json={
            "device_name": "Test Phone",
            "android_model": "Pixel Test",
            "fcm_token": f"fcm-{uuid.uuid4().hex}",
            "device_public_key_ed25519": pub_b64,
        },
        headers=headers,
    )
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["device_id"]
    assert data["server_public_key_ed25519"]
    assert data["server_signing_kid"]

    from app.core.security import get_server_public_key_b64

    assert data["server_public_key_ed25519"] == get_server_public_key_b64()


async def test_register_upsert_same_fcm_token(client, db_session):
    user, headers, _, device = await make_user_and_device(client, db_session)
    fcm_token = f"fcm-{uuid.uuid4().hex}"
    _, first = await register_device(
        client, headers, fcm_token=fcm_token, device_name="Old Name"
    )
    _, second = await register_device(
        client, headers, fcm_token=fcm_token, device_name="New Name"
    )
    assert second["device_id"] == first["device_id"]
    # The upsert updated the name instead of creating a second device.
    r = await client.patch(
        f"/api/v1/devices/{first['device_id']}/settings",
        json={},
        headers=headers,
    )
    assert r.status_code == 200, r.text
    assert r.json()["device_name"] == "New Name"


async def test_patch_threshold_validation(client, db_session):
    _, headers, _, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]

    r = await client.patch(
        f"/api/v1/devices/{device_id}/settings",
        json={"similarity_threshold": 0.49},
        headers=headers,
    )
    assert r.status_code == 422, r.text

    r = await client.patch(
        f"/api/v1/devices/{device_id}/settings",
        json={"similarity_threshold": 0.86},
        headers=headers,
    )
    assert r.status_code == 422, r.text

    r = await client.patch(
        f"/api/v1/devices/{device_id}/settings",
        json={"similarity_threshold": 0.65},
        headers=headers,
    )
    assert r.status_code == 200, r.text
    assert r.json()["similarity_threshold"] == 0.65


async def test_patch_other_users_device_404(client, db_session):
    _, headers_a, _, _ = await make_user_and_device(client, db_session)
    _, _, _, device_b = await make_user_and_device(client, db_session)
    r = await client.patch(
        f"/api/v1/devices/{device_b['device_id']}/settings",
        json={"similarity_threshold": 0.70},
        headers=headers_a,
    )
    assert r.status_code == 404, r.text
