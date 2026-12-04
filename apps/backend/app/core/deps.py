"""FastAPI dependencies: database session, Redis, authenticated user."""

import uuid
from collections.abc import AsyncGenerator

import jwt
from fastapi import Depends, Request
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.config import settings
from app.core.errors import ApiError
from app.core.redis_client import get_redis
from app.db.models import User
from app.db.session import async_session

_bearer = HTTPBearer(auto_error=False)


async def get_db() -> AsyncGenerator[AsyncSession, None]:
    async with async_session() as session:
        yield session


async def get_redis_dep():
    return get_redis()


async def get_current_user(
    request: Request,
    credentials: HTTPAuthorizationCredentials = Depends(_bearer),
    db: AsyncSession = Depends(get_db),
    redis=Depends(get_redis_dep),
) -> User:
    unauthorized = ApiError(401, "UNAUTHORIZED", "توکن نامعتبر است")
    if credentials is None:
        raise unauthorized
    try:
        payload = jwt.decode(
            credentials.credentials,
            settings.jwt_secret,
            algorithms=[settings.jwt_algorithm],
        )
    except Exception:
        raise unauthorized
    if payload.get("type") != "access":
        raise unauthorized
    subject = payload.get("sub")
    if not subject:
        raise unauthorized
    # Logout revocation: a denylisted access-token jti (see /auth/logout)
    # is rejected even before its 15-minute expiry. Tokens issued before
    # R1 have no jti and skip this check.
    jti = payload.get("jti")
    if jti:
        request.state.access_token_jti = jti
        if await redis.exists(f"access_revoked:{jti}"):
            raise unauthorized
    try:
        user_id = uuid.UUID(str(subject))
    except ValueError:
        raise unauthorized
    result = await db.execute(select(User).where(User.id == user_id))
    user = result.scalar_one_or_none()
    if user is None:
        raise unauthorized
    return user
