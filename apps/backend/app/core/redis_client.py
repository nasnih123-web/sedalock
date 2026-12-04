"""Module-singleton async Redis client.

Only these Redis commands are used anywhere in the codebase (a test fake
implements the same surface): get, set (with ex=), getdel, incr, expire,
delete, sadd, srem, smembers, exists.
"""

import redis.asyncio as redis

from app.core.config import settings

_redis: redis.Redis | None = None


def get_redis() -> redis.Redis:
    global _redis
    if _redis is None:
        _redis = redis.Redis.from_url(settings.redis_url, decode_responses=True)
    return _redis
