"""Async in-memory fake for the Redis surface the backend uses.

Mirrors ``redis.asyncio`` with ``decode_responses=True`` (the backend's
configuration in ``app/core/redis_client.py``): string keys and values.
TTL is enforced via stored expiry timestamps, lazily expired on access.
"""

import asyncio
import time


class FakeRedis:
    """Minimal async Redis fake: get/set/getdel/incr/expire/delete/sadd/smembers/exists."""

    def __init__(self) -> None:
        self._strings: dict[str, str] = {}
        self._sets: dict[str, set[str]] = {}
        self._expiry: dict[str, float] = {}
        self._lock = asyncio.Lock()

    def _is_expired(self, key: str) -> bool:
        exp = self._expiry.get(key)
        if exp is None:
            return False
        if time.monotonic() >= exp:
            self._strings.pop(key, None)
            self._sets.pop(key, None)
            self._expiry.pop(key, None)
            return True
        return False

    def _check(self, key: str) -> None:
        self._is_expired(key)

    async def get(self, key: str):
        async with self._lock:
            self._check(key)
            return self._strings.get(key)

    async def set(self, key: str, value, ex: int | None = None, px: int | None = None) -> bool:
        async with self._lock:
            self._check(key)
            self._strings[key] = value if isinstance(value, str) else str(value)
            self._sets.pop(key, None)
            if ex is not None:
                self._expiry[key] = time.monotonic() + float(ex)
            elif px is not None:
                self._expiry[key] = time.monotonic() + float(px) / 1000.0
            else:
                self._expiry.pop(key, None)
            return True

    async def getdel(self, key: str):
        async with self._lock:
            self._check(key)
            value = self._strings.pop(key, None)
            self._expiry.pop(key, None)
            return value

    async def incr(self, key: str) -> int:
        async with self._lock:
            self._check(key)
            current = int(self._strings.get(key, "0"))
            current += 1
            self._strings[key] = str(current)
            return current

    async def expire(self, key: str, seconds: int) -> bool:
        async with self._lock:
            self._check(key)
            if key not in self._strings and key not in self._sets:
                return False
            self._expiry[key] = time.monotonic() + float(seconds)
            return True

    async def delete(self, *keys: str) -> int:
        async with self._lock:
            removed = 0
            for key in keys:
                self._check(key)
                if self._strings.pop(key, None) is not None:
                    removed += 1
                if self._sets.pop(key, None) is not None:
                    removed += 1
                self._expiry.pop(key, None)
            return removed

    async def sadd(self, key: str, *members: str) -> int:
        async with self._lock:
            self._check(key)
            members = {m if isinstance(m, str) else str(m) for m in members}
            existing = self._sets.setdefault(key, set())
            added = len(members - existing)
            existing |= members
            return added

    async def srem(self, key: str, *members: str) -> int:
        async with self._lock:
            self._check(key)
            existing = self._sets.get(key, set())
            members = {m if isinstance(m, str) else str(m) for m in members}
            removed = len(existing & members)
            existing -= members
            return removed

    async def smembers(self, key: str):
        async with self._lock:
            self._check(key)
            return set(self._sets.get(key, set()))

    async def exists(self, *keys: str) -> int:
        async with self._lock:
            found = 0
            for key in keys:
                if not self._is_expired(key) and (
                    key in self._strings or key in self._sets
                ):
                    found += 1
            return found
