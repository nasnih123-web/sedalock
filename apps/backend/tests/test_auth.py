"""Auth tests: register / login / refresh rotation / reuse detection."""

import uuid

from tests.conftest import auth_headers, make_user


def _reg_body(identifier=None):
    return {
        "phone_or_email": identifier or f"user-{uuid.uuid4().hex[:10]}@example.com",
        "password": "TestPass123",
        "display_name": "Test User",
        "emergency_pin": "123456",
    }


async def test_register_success(client):
    body = _reg_body()
    r = await client.post("/api/v1/auth/register", json=body)
    assert r.status_code in (200, 201), r.text
    data = r.json()
    assert data["token_type"] == "bearer"
    assert data["access_token"]
    assert data["refresh_token"]


async def test_register_duplicate_409(client):
    body = _reg_body()
    r1 = await client.post("/api/v1/auth/register", json=body)
    assert r1.status_code in (200, 201), r1.text
    r2 = await client.post("/api/v1/auth/register", json=body)
    assert r2.status_code == 409, r2.text
    assert r2.json()["error_code"] == "USER_EXISTS"


async def test_login_success(client, db_session):
    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    assert headers["Authorization"].startswith("Bearer ")


async def test_login_wrong_password_401(client, db_session):
    user = await make_user(db_session)
    r = await client.post(
        "/api/v1/auth/login",
        json={"phone_or_email": user.phone_or_email, "password": "WrongPass123"},
    )
    assert r.status_code == 401, r.text
    assert r.json()["error_code"] == "INVALID_CREDENTIALS"


async def test_login_rate_limit_429_on_6th_attempt(client, db_session):
    """5 failed logins are 401; the 6th failed attempt is 429 LOGIN_RATE_LIMITED."""
    user = await make_user(db_session)
    for attempt in range(1, 6):
        r = await client.post(
            "/api/v1/auth/login",
            json={"phone_or_email": user.phone_or_email, "password": "WrongPass123"},
        )
        assert r.status_code == 401, (
            f"attempt {attempt}: expected 401, got {r.status_code} {r.text}"
        )
        assert r.json()["error_code"] == "INVALID_CREDENTIALS"
    r = await client.post(
        "/api/v1/auth/login",
        json={"phone_or_email": user.phone_or_email, "password": "WrongPass123"},
    )
    assert r.status_code == 429, r.text
    assert r.json()["error_code"] == "LOGIN_RATE_LIMITED"


async def test_refresh_rotation_rejects_old_token(client):
    body = _reg_body()
    r = await client.post("/api/v1/auth/register", json=body)
    assert r.status_code in (200, 201), r.text
    old_refresh = r.json()["refresh_token"]

    r2 = await client.post("/api/v1/auth/refresh", json={"refresh_token": old_refresh})
    assert r2.status_code == 200, r2.text
    new_refresh = r2.json()["refresh_token"]
    assert new_refresh != old_refresh
    assert r2.json()["access_token"]

    r3 = await client.post("/api/v1/auth/refresh", json={"refresh_token": old_refresh})
    assert r3.status_code == 401, r3.text


async def test_refresh_reuse_revokes_whole_family(client):
    """Presenting a rotated-out refresh token revokes the entire family:
    a fresh token from the same family is then rejected too."""
    body = _reg_body()
    r = await client.post("/api/v1/auth/register", json=body)
    assert r.status_code in (200, 201), r.text
    refresh_1 = r.json()["refresh_token"]

    r2 = await client.post("/api/v1/auth/refresh", json={"refresh_token": refresh_1})
    assert r2.status_code == 200, r2.text
    refresh_2 = r2.json()["refresh_token"]

    r3 = await client.post("/api/v1/auth/refresh", json={"refresh_token": refresh_2})
    assert r3.status_code == 200, r3.text
    refresh_3 = r3.json()["refresh_token"]

    # Reuse the rotated-out token: family revocation must trigger.
    r4 = await client.post("/api/v1/auth/refresh", json={"refresh_token": refresh_1})
    assert r4.status_code == 401, r4.text
    assert r4.json()["error_code"] == "TOKEN_FAMILY_REVOKED"

    # A fresh token from the same (now revoked) family is also rejected.
    r5 = await client.post("/api/v1/auth/refresh", json={"refresh_token": refresh_3})
    assert r5.status_code == 401, r5.text
