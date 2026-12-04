"""Lock-command rate limiting backed by Redis."""

from app.core.config import settings
from app.core.errors import ApiError


async def check_lock_rate_limit(redis, device_id: str) -> None:
    if await redis.exists(f"lockout:{device_id}"):
        raise ApiError(
            429,
            "LOCKOUT_ACTIVE",
            "دستگاه به‌طور موقت قفل شده است؛ لطفاً چند دقیقه دیگر تلاش کنید "
            "یا از پین اضطراری استفاده کنید",
        )


async def record_failed_lock_attempt(redis, device_id: str) -> None:
    count = await redis.incr(f"lockfail:{device_id}")
    if count == 1:
        await redis.expire(f"lockfail:{device_id}", settings.failed_lock_window_seconds)
    if count >= settings.max_failed_lock_attempts:
        await redis.set(f"lockout:{device_id}", "1", ex=settings.lockout_seconds)
        await redis.delete(f"lockfail:{device_id}")


async def clear_lock_failures(redis, device_id: str) -> None:
    await redis.delete(f"lockfail:{device_id}")
    await redis.delete(f"lockout:{device_id}")


# --- Emergency PIN: its own attempt limit, separate from voice lockout ---
# The PIN stays usable during a voice-lock lockout by design, but it is
# NOT an unlimited master key: too many wrong PINs lock the PIN path.


async def check_pin_rate_limit(redis, user_id: str, device_id: str) -> None:
    if await redis.exists(f"pin_lockout:{user_id}:{device_id}"):
        raise ApiError(
            429,
            "PIN_LOCKED_OUT",
            "پین اضطراری به‌طور موقت قفل شده است؛ لطفاً چند دقیقه دیگر "
            "تلاش کنید",
        )


async def record_failed_pin_attempt(redis, user_id: str, device_id: str) -> None:
    key = f"pin_fail:{user_id}:{device_id}"
    count = await redis.incr(key)
    if count == 1:
        await redis.expire(key, settings.pin_window_seconds)
    if count >= settings.pin_max_attempts:
        await redis.set(
            f"pin_lockout:{user_id}:{device_id}",
            "1",
            ex=settings.pin_lockout_seconds,
        )
        await redis.delete(key)


async def clear_pin_failures(redis, user_id: str, device_id: str) -> None:
    await redis.delete(f"pin_fail:{user_id}:{device_id}")
    await redis.delete(f"pin_lockout:{user_id}:{device_id}")
