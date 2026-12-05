"""Password reset: generic responses, hashed single-use tokens, revocation.

The email transport is stubbed per test (the ONLY stub in this file):
``send_password_reset_email`` in ``app.api.auth`` is replaced with a
recorder, so no real email is sent. The token the "email" carries is
the raw token the user would paste from their inbox.
"""

import hashlib
import json
import uuid

import pytest

from app.api import auth as auth_module
from app.core.errors import EmailNotConfigured
from tests.conftest import make_user

_GENERIC = (
    "اگر حسابی با این ایمیل وجود داشته باشد، "
    "لینک بازنشانی رمز عبور ارسال شد."
)


@pytest.fixture
def sent_emails(monkeypatch):
    """Recorded password-reset emails (to_email / reset_code / reset_link)."""
    sent = []

    async def fake_send(*, to_email, reset_code, reset_link):
        sent.append(
            {"to_email": to_email, "reset_code": reset_code, "reset_link": reset_link}
        )

    monkeypatch.setattr(auth_module, "send_password_reset_email", fake_send)
    return sent


def _token_hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


async def _request_reset(client, identifier):
    return await client.post(
        "/api/v1/auth/request-reset", json={"phone_or_email": identifier}
    )


async def test_request_reset_unknown_email_generic(client, sent_emails, fake_redis):
    """Unknown account: same 200 + generic message, no email, no token."""
    r = await _request_reset(client, f"nobody-{uuid.uuid4().hex[:8]}@example.com")
    assert r.status_code == 200, r.text
    assert r.json()["message"] == _GENERIC
    assert sent_emails == []
    assert fake_redis._strings == {} or not any(
        k.startswith("pwdreset:") for k in fake_redis._strings
    )


async def test_request_reset_known_email_sends_and_stores_hash_only(
    client, db_session, sent_emails, fake_redis
):
    """Known email account: email sent; only the token HASH is stored."""
    user = await make_user(db_session)
    r = await _request_reset(client, user.phone_or_email)
    assert r.status_code == 200, r.text
    assert r.json()["message"] == _GENERIC  # identical to the unknown case
    assert len(sent_emails) == 1
    assert sent_emails[0]["to_email"] == user.phone_or_email

    token = sent_emails[0]["reset_code"]
    assert token not in json.dumps(list(fake_redis._strings.values()))
    assert token not in " ".join(fake_redis._strings.keys())
    stored = await fake_redis.get(f"pwdreset:{_token_hash(token)}")
    assert stored is not None
    assert str(user.id) in stored


async def test_request_reset_phone_identifier_sends_nothing(
    client, db_session, sent_emails
):
    """Phone-only account: no email exists to send to -- generic reply."""
    user = await make_user(db_session, identifier="09123456789")
    r = await _request_reset(client, user.phone_or_email)
    assert r.status_code == 200, r.text
    assert r.json()["message"] == _GENERIC
    assert sent_emails == []


async def test_request_reset_rate_limited_on_6th_attempt(client, sent_emails):
    """5 requests per identifier per hour; the 6th is 429."""
    identifier = f"ratelimit-{uuid.uuid4().hex[:8]}@example.com"
    for attempt in range(1, 6):
        r = await _request_reset(client, identifier)
        assert r.status_code == 200, f"attempt {attempt}: {r.status_code} {r.text}"
    r = await _request_reset(client, identifier)
    assert r.status_code == 429, r.text
    assert r.json()["error_code"] == "RESET_RATE_LIMITED"


async def test_request_reset_email_failure_discards_token(
    client, db_session, monkeypatch, fake_redis
):
    """Fail closed: when the email cannot be sent, no usable token stays
    behind -- the request still returns the generic message."""

    async def failing_send(*, to_email, reset_code, reset_link):
        raise EmailNotConfigured()

    monkeypatch.setattr(auth_module, "send_password_reset_email", failing_send)
    user = await make_user(db_session)
    r = await _request_reset(client, user.phone_or_email)
    assert r.status_code == 200, r.text
    assert r.json()["message"] == _GENERIC
    assert not any(k.startswith("pwdreset:") for k in fake_redis._strings)
    assert not any(k.startswith("pwdreset_user:") for k in fake_redis._strings)


async def _reset_token_for(client, sent_emails, identifier):
    r = await _request_reset(client, identifier)
    assert r.status_code == 200, r.text
    assert len(sent_emails) == 1
    return sent_emails[0]["reset_code"]


async def test_confirm_reset_success_rotates_password_and_revokes_sessions(
    client, db_session, sent_emails
):
    """New password works, old password fails, old refresh token is dead."""
    user = await make_user(db_session)
    login_r = await client.post(
        "/api/v1/auth/login",
        json={"phone_or_email": user.phone_or_email, "password": "TestPass123"},
    )
    assert login_r.status_code == 200, login_r.text
    old_refresh = login_r.json()["refresh_token"]

    token = await _reset_token_for(client, sent_emails, user.phone_or_email)
    r = await client.post(
        "/api/v1/auth/confirm-reset",
        json={"token": token, "new_password": "NewPass456"},
    )
    assert r.status_code == 200, r.text
    assert r.json()["password_reset"] is True

    # Old password is dead; new password logs in.
    r_old = await client.post(
        "/api/v1/auth/login",
        json={"phone_or_email": user.phone_or_email, "password": "TestPass123"},
    )
    assert r_old.status_code == 401, r_old.text
    r_new = await client.post(
        "/api/v1/auth/login",
        json={"phone_or_email": user.phone_or_email, "password": "NewPass456"},
    )
    assert r_new.status_code == 200, r_new.text

    # The pre-reset refresh token (every session) is revoked.
    r_refresh = await client.post(
        "/api/v1/auth/refresh", json={"refresh_token": old_refresh}
    )
    assert r_refresh.status_code == 401, r_refresh.text


async def test_confirm_reset_token_single_use(client, db_session, sent_emails):
    """A token works exactly once; the second use is 400."""
    user = await make_user(db_session)
    token = await _reset_token_for(client, sent_emails, user.phone_or_email)
    r1 = await client.post(
        "/api/v1/auth/confirm-reset",
        json={"token": token, "new_password": "NewPass456"},
    )
    assert r1.status_code == 200, r1.text
    r2 = await client.post(
        "/api/v1/auth/confirm-reset",
        json={"token": token, "new_password": "OtherPass789"},
    )
    assert r2.status_code == 400, r2.text
    assert r2.json()["error_code"] == "INVALID_RESET_TOKEN"
    # The second attempt did NOT change the password again.
    r_login = await client.post(
        "/api/v1/auth/login",
        json={"phone_or_email": user.phone_or_email, "password": "NewPass456"},
    )
    assert r_login.status_code == 200, r_login.text


async def test_confirm_reset_invalid_token_400(client):
    r = await client.post(
        "/api/v1/auth/confirm-reset",
        json={"token": "never-issued-token", "new_password": "NewPass456"},
    )
    assert r.status_code == 400, r.text
    assert r.json()["error_code"] == "INVALID_RESET_TOKEN"


async def test_confirm_reset_short_password_rejected_before_consuming_token(
    client, db_session, sent_emails
):
    """A too-short new password is 422 and the token stays usable."""
    user = await make_user(db_session)
    token = await _reset_token_for(client, sent_emails, user.phone_or_email)
    r_short = await client.post(
        "/api/v1/auth/confirm-reset",
        json={"token": token, "new_password": "short"},
    )
    assert r_short.status_code == 422, r_short.text
    r_ok = await client.post(
        "/api/v1/auth/confirm-reset",
        json={"token": token, "new_password": "NewPass456"},
    )
    assert r_ok.status_code == 200, r_ok.text
