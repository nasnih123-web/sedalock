"""Auth API: register, login, refresh-token rotation, password reset."""

import json
import logging
import secrets
import uuid

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.config import settings
from app.core.deps import get_current_user, get_db, get_redis_dep
from app.core.errors import ApiError
from app.core.security import (
    create_access_token,
    create_refresh_token,
    hash_password,
    hash_token,
    verify_password,
)
from app.db.models import User
from app.services.email import send_password_reset_email

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/auth")

_REFRESH_TTL_SECONDS = settings.refresh_token_expire_days * 24 * 3600

# Password reset: the response is identical whether or not the account
# exists, so the endpoint never leaks account existence.
_RESET_TOKEN_TTL_SECONDS = settings.password_reset_token_ttl_seconds
_RESET_MAX_PER_HOUR = settings.password_reset_max_requests_per_hour
_RESET_MAX_PER_IP_PER_HOUR = settings.password_reset_max_requests_per_ip_per_hour
_GENERIC_RESET_MESSAGE = (
    "اگر حسابی با این ایمیل وجود داشته باشد، "
    "لینک بازنشانی رمز عبور ارسال شد."
)


class RegisterIn(BaseModel):
    phone_or_email: str = Field(min_length=1, max_length=255)
    password: str = Field(min_length=8)
    display_name: str = Field(min_length=1, max_length=120)
    emergency_pin: str = Field(pattern=r"^\d{6}$")


class LoginIn(BaseModel):
    phone_or_email: str
    password: str


class RefreshIn(BaseModel):
    refresh_token: str


class LogoutIn(BaseModel):
    # The refresh token of the session being logged out. When omitted,
    # only the current access token is denylisted (the refresh family
    # survives until it expires or /logout-all is called).
    refresh_token: str | None = None


class RequestResetIn(BaseModel):
    phone_or_email: str = Field(min_length=1, max_length=255)


class ConfirmResetIn(BaseModel):
    # The code/token from the reset email. Long opaque token; only its
    # sha256 hash is ever stored (see _RESET_TOKEN_TTL_SECONDS).
    token: str = Field(min_length=1, max_length=512)
    # Same minimum-length rule as registration.
    new_password: str = Field(min_length=8)


class MessageOut(BaseModel):
    message: str


class PasswordResetOut(BaseModel):
    password_reset: bool = True


class TokenOut(BaseModel):
    access_token: str
    refresh_token: str
    token_type: str = "bearer"


def _make_refresh_token(family_id: str) -> tuple[str, str]:
    jti = str(uuid.uuid4())
    secret = secrets.token_urlsafe(32)
    return f"{jti}.{secret}", jti


async def _issue_token_pair(
    user: User, redis, family_id: str | None = None
) -> TokenOut:
    if family_id is None:
        token_str, jti, family_id = create_refresh_token()
    else:
        token_str, jti = _make_refresh_token(family_id)
    _, secret = token_str.split(".", 1)
    access_token = create_access_token(str(user.id))
    payload = {
        "user_id": str(user.id),
        "family_id": family_id,
        "token_hash": hash_token(secret),
    }
    await redis.set(f"refresh:{jti}", json.dumps(payload), ex=_REFRESH_TTL_SECONDS)
    await redis.sadd(f"refresh_family:{family_id}", jti)
    await redis.expire(f"refresh_family:{family_id}", _REFRESH_TTL_SECONDS)
    # Per-user index of families, so /logout-all can revoke every
    # session without scanning keys.
    await redis.sadd(f"refresh_user_families:{user.id}", family_id)
    await redis.expire(
        f"refresh_user_families:{user.id}", _REFRESH_TTL_SECONDS
    )
    lookup = {"jti": jti, "family_id": family_id, "consumed": False}
    await redis.set(
        f"refresh_lookup:{hash_token(token_str)}",
        json.dumps(lookup),
        ex=_REFRESH_TTL_SECONDS,
    )
    return TokenOut(access_token=access_token, refresh_token=token_str)


async def _revoke_family(redis, family_id: str, user_id: str | None = None) -> None:
    members = await redis.smembers(f"refresh_family:{family_id}")
    for jti in members or []:
        await redis.delete(f"refresh:{jti}")
    await redis.delete(f"refresh_family:{family_id}")
    if user_id is not None:
        await redis.srem(f"refresh_user_families:{user_id}", family_id)
    await redis.set(
        f"refresh_family_revoked:{family_id}", "1", ex=_REFRESH_TTL_SECONDS
    )


async def _deny_current_access_token(request: Request, redis) -> None:
    """Denylist the access token used for this request until its expiry."""
    jti = getattr(request.state, "access_token_jti", None)
    if jti:
        await redis.set(
            f"access_revoked:{jti}",
            "1",
            ex=settings.access_token_expire_minutes * 60,
        )


async def _revoke_family_for_token(redis, refresh_token: str) -> str | None:
    """Revoke the family a refresh token belongs to; returns family_id."""
    if "." not in refresh_token:
        return None
    jti, _secret = refresh_token.split(".", 1)
    stored_raw = await redis.get(f"refresh:{jti}")
    if stored_raw is not None:
        return json.loads(stored_raw)["family_id"]
    lookup_raw = await redis.get(f"refresh_lookup:{hash_token(refresh_token)}")
    if lookup_raw is not None:
        return json.loads(lookup_raw)["family_id"]
    return None


@router.post("/register", response_model=TokenOut)
async def register(
    body: RegisterIn,
    db: AsyncSession = Depends(get_db),
    redis=Depends(get_redis_dep),
):
    result = await db.execute(
        select(User).where(User.phone_or_email == body.phone_or_email)
    )
    if result.scalar_one_or_none() is not None:
        raise ApiError(409, "USER_EXISTS", "کاربری با این مشخصات وجود دارد")
    user = User(
        phone_or_email=body.phone_or_email,
        password_hash=hash_password(body.password),
        display_name=body.display_name,
        emergency_pin_hash=hash_password(body.emergency_pin),
    )
    db.add(user)
    await db.commit()
    await db.refresh(user)
    return await _issue_token_pair(user, redis)


@router.post("/login", response_model=TokenOut)
async def login(
    body: LoginIn,
    db: AsyncSession = Depends(get_db),
    redis=Depends(get_redis_dep),
):
    result = await db.execute(
        select(User).where(User.phone_or_email == body.phone_or_email)
    )
    user = result.scalar_one_or_none()
    if user is None or not verify_password(user.password_hash, body.password):
        count = await redis.incr(f"login_fail:{body.phone_or_email}")
        if count == 1:
            await redis.expire(f"login_fail:{body.phone_or_email}", 300)
        if count > 5:
            raise ApiError(
                429,
                "LOGIN_RATE_LIMITED",
                "تلاش‌های ناموفق زیاد است؛ ۵ دقیقه صبر کنید",
            )
        raise ApiError(401, "INVALID_CREDENTIALS", "اطلاعات ورود نادرست است")
    await redis.delete(f"login_fail:{body.phone_or_email}")
    return await _issue_token_pair(user, redis)


@router.post("/refresh", response_model=TokenOut)
async def refresh(
    body: RefreshIn,
    db: AsyncSession = Depends(get_db),
    redis=Depends(get_redis_dep),
):
    token = body.refresh_token
    if "." not in token:
        raise ApiError(401, "INVALID_REFRESH_TOKEN", "توکن تازه‌سازی نامعتبر است")
    jti, secret = token.split(".", 1)
    stored_raw = await redis.get(f"refresh:{jti}")
    if stored_raw is None:
        lookup_raw = await redis.get(f"refresh_lookup:{hash_token(token)}")
        if lookup_raw is not None:
            lookup = json.loads(lookup_raw)
            if lookup.get("consumed") is True:
                await _revoke_family(redis, lookup["family_id"])
                raise ApiError(
                    401,
                    "TOKEN_FAMILY_REVOKED",
                    "خانواده توکن باطل شد؛ لطفاً دوباره وارد شوید",
                )
        raise ApiError(401, "INVALID_REFRESH_TOKEN", "توکن تازه‌سازی نامعتبر است")
    stored = json.loads(stored_raw)
    if stored.get("token_hash") != hash_token(secret):
        raise ApiError(401, "INVALID_REFRESH_TOKEN", "توکن تازه‌سازی نامعتبر است")
    family_id = stored["family_id"]
    if await redis.exists(f"refresh_family_revoked:{family_id}"):
        raise ApiError(
            401,
            "TOKEN_FAMILY_REVOKED",
            "خانواده توکن باطل شد؛ لطفاً دوباره وارد شوید",
        )
    # Mark the old token consumed, then rotate within the same family.
    lookup_key = f"refresh_lookup:{hash_token(token)}"
    consumed = {"jti": jti, "family_id": family_id, "consumed": True}
    await redis.set(lookup_key, json.dumps(consumed), ex=_REFRESH_TTL_SECONDS)
    await redis.delete(f"refresh:{jti}")
    result = await db.execute(select(User).where(User.id == uuid.UUID(stored["user_id"])))
    user = result.scalar_one_or_none()
    if user is None:
        raise ApiError(401, "INVALID_REFRESH_TOKEN", "توکن تازه‌سازی نامعتبر است")
    return await _issue_token_pair(user, redis, family_id=family_id)


@router.post("/logout")
async def logout(
    body: LogoutIn,
    request: Request,
    user: User = Depends(get_current_user),
    redis=Depends(get_redis_dep),
):
    """Log out one session: revoke its refresh-token family and denylist
    the current access token (15 min max, until its natural expiry)."""
    families_revoked = 0
    if body.refresh_token:
        family_id = await _revoke_family_for_token(redis, body.refresh_token)
        if family_id is not None:
            await _revoke_family(redis, family_id, user_id=str(user.id))
            families_revoked += 1
    await _deny_current_access_token(request, redis)
    return {"logged_out": True, "families_revoked": families_revoked}


@router.post("/logout-all")
async def logout_all(
    request: Request,
    user: User = Depends(get_current_user),
    redis=Depends(get_redis_dep),
):
    """Log out everywhere: revoke ALL refresh-token families of this user
    and denylist the current access token."""
    families = await redis.smembers(f"refresh_user_families:{user.id}")
    families = list(families or [])
    for family_id in families:
        await _revoke_family(redis, family_id, user_id=str(user.id))
    await redis.delete(f"refresh_user_families:{user.id}")
    await _deny_current_access_token(request, redis)
    return {"logged_out": True, "families_revoked": len(families)}


# --------------------------------------------------------------------------
# Password reset (fail-closed, no account-existence leak)
# --------------------------------------------------------------------------

async def _check_reset_rate_limit(
    redis, identifier: str, client_host: str | None
) -> None:
    """Per-identifier + per-IP limits, checked BEFORE any account lookup
    so a 429 never reveals whether the account exists."""
    ident_key = f"pwdreset_limit:{hash_token(identifier.strip().lower())}"
    count = await redis.incr(ident_key)
    if count == 1:
        await redis.expire(ident_key, 3600)
    if count > _RESET_MAX_PER_HOUR:
        raise ApiError(
            429,
            "RESET_RATE_LIMITED",
            "درخواست‌های بازنشانی رمز عبور زیاد است؛ یک ساعت دیگر تلاش کنید",
        )
    if client_host:
        ip_key = f"pwdreset_ip_limit:{hash_token(client_host)}"
        count = await redis.incr(ip_key)
        if count == 1:
            await redis.expire(ip_key, 3600)
        if count > _RESET_MAX_PER_IP_PER_HOUR:
            raise ApiError(
                429,
                "RESET_RATE_LIMITED",
                "درخواست‌های بازنشانی رمز عبور زیاد است؛ یک ساعت دیگر تلاش کنید",
            )


def _reset_link(token: str) -> str | None:
    base = settings.app_base_url.rstrip("/") if settings.app_base_url else ""
    if not base:
        return None
    return f"{base}/reset-password?token={token}"


async def _revoke_all_refresh_families(redis, user: User) -> int:
    """Revoke every refresh-token family of a user (used after a reset)."""
    families = await redis.smembers(f"refresh_user_families:{user.id}")
    families = list(families or [])
    for family_id in families:
        await _revoke_family(redis, family_id, user_id=str(user.id))
    await redis.delete(f"refresh_user_families:{user.id}")
    return len(families)


@router.post("/request-reset", response_model=MessageOut)
async def request_reset(
    body: RequestResetIn,
    request: Request,
    db: AsyncSession = Depends(get_db),
    redis=Depends(get_redis_dep),
):
    """Request a password-reset email.

    Always returns the same generic message -- whether the account
    exists, whether the identifier is a phone (no email to send to), or
    whether email is unconfigured. A reset token is issued ONLY when an
    email account exists AND the email was actually sent: on any send
    failure the token is discarded immediately (fail closed).
    """
    identifier = body.phone_or_email.strip()
    client_host = request.client.host if request.client else None
    await _check_reset_rate_limit(redis, identifier, client_host)
    user = None
    if "@" in identifier:
        result = await db.execute(
            select(User).where(User.phone_or_email == identifier)
        )
        user = result.scalar_one_or_none()
    if user is not None:
        token = secrets.token_urlsafe(32)
        token_hash = hash_token(token)
        # A new request invalidates any outstanding token for this user.
        old_hash = await redis.get(f"pwdreset_user:{user.id}")
        if old_hash:
            await redis.delete(f"pwdreset:{old_hash}")
        payload = json.dumps({"user_id": str(user.id)})
        await redis.set(
            f"pwdreset:{token_hash}", payload, ex=_RESET_TOKEN_TTL_SECONDS
        )
        await redis.set(
            f"pwdreset_user:{user.id}", token_hash, ex=_RESET_TOKEN_TTL_SECONDS
        )
        try:
            await send_password_reset_email(
                to_email=identifier,
                reset_code=token,
                reset_link=_reset_link(token),
            )
        except Exception:
            # Fail closed: the email never went out, so nobody can know
            # this token -- discard it instead of leaving it usable.
            await redis.delete(
                f"pwdreset:{token_hash}", f"pwdreset_user:{user.id}"
            )
            logger.exception(
                "password-reset email failed for user %s; token discarded",
                user.id,
            )
    return MessageOut(message=_GENERIC_RESET_MESSAGE)


@router.post("/confirm-reset", response_model=PasswordResetOut)
async def confirm_reset(
    body: ConfirmResetIn,
    db: AsyncSession = Depends(get_db),
    redis=Depends(get_redis_dep),
):
    """Reset the password with a token from the reset email.

    The token is consumed atomically (getdel) so it is single-use, and
    expires 15 minutes after issue (Redis TTL). On success the new
    password uses the same Argon2 hashing as registration, and ALL
    refresh-token families of the user are revoked -- every session is
    logged out.
    """
    token_hash = hash_token(body.token)
    # Atomic consume: a second attempt with the same token finds nothing.
    stored_raw = await redis.getdel(f"pwdreset:{token_hash}")
    if stored_raw is None:
        raise ApiError(
            400,
            "INVALID_RESET_TOKEN",
            "لینک یا کد بازنشانی نامعتبر یا منقضی شده است",
        )
    stored = json.loads(stored_raw)
    await redis.delete(f"pwdreset_user:{stored['user_id']}")
    result = await db.execute(
        select(User).where(User.id == uuid.UUID(stored["user_id"]))
    )
    user = result.scalar_one_or_none()
    if user is None:
        raise ApiError(
            400,
            "INVALID_RESET_TOKEN",
            "لینک یا کد بازنشانی نامعتبر یا منقضی شده است",
        )
    user.password_hash = hash_password(body.new_password)
    await db.commit()
    await _revoke_all_refresh_families(redis, user)
    return PasswordResetOut(password_reset=True)
