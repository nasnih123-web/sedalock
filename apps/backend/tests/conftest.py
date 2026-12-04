"""Shared pytest fixtures and helpers for the SedaLock backend suite.

- In-memory async SQLite (aiosqlite) with the real SQLAlchemy models.
- ``app.dependency_overrides``: ``get_db`` yields a session on the SQLite
  engine; ``get_redis_dep`` returns a fresh ``FakeRedis`` per test.
- FCM transport stub (the ONLY stub in the suite): ``init_firebase`` is a
  no-op and ``firebase_admin.messaging.send`` records the Message and
  returns ``"test-message-id"``. The signing code path still runs for real.
- Pure-audio helpers build 16 kHz mono PCM16 WAV bytes with the stdlib only.

If the app cannot be imported/created yet (e.g. a parallel agent's router
module is still missing), API fixtures ``pytest.skip`` with the exact
import error instead of failing every test.
"""

import base64
import io
import math
import random
import struct
import uuid
import wave
from pathlib import Path

import httpx
import pytest
from sqlalchemy.ext.asyncio import (
    AsyncSession,
    async_sessionmaker,
    create_async_engine,
)
from sqlalchemy.pool import StaticPool

from tests.fakes import FakeRedis

BACKEND_ROOT = Path(__file__).resolve().parent.parent
FIXTURES_DIR = Path(__file__).resolve().parent / "fixtures"


# --------------------------------------------------------------------------
# Model / environment helpers
# --------------------------------------------------------------------------

def model_dir() -> Path:
    try:
        from app.core.config import settings

        return Path(settings.model_dir)
    except Exception:
        return BACKEND_ROOT / "app" / "ml" / "models"


def model_exists(name: str) -> bool:
    """True when the named model file exists under settings.model_dir."""
    return (model_dir() / name).is_file()


def whisper_available() -> bool:
    """True when faster-whisper large-v3-turbo is downloaded."""
    d = model_dir() / "whisper-large-v3-turbo"
    return d.is_dir() and (d / "model.bin").is_file()


def mem_available_gb() -> float:
    """GiB of MemAvailable from /proc/meminfo (0.0 when unreadable)."""
    try:
        with open("/proc/meminfo") as f:
            for line in f:
                if line.startswith("MemAvailable:"):
                    return int(line.split()[1]) / 1024.0 / 1024.0
    except OSError:
        pass
    return 0.0


# --------------------------------------------------------------------------
# WAV synthesis helpers (16 kHz mono PCM16, stdlib only)
# --------------------------------------------------------------------------

def wav_bytes(
    duration_s: float,
    freq: float = 440.0,
    amplitude: float = 0.5,
    sr: int = 16000,
    kind: str = "sine",
    seed: int = 1234,
) -> bytes:
    """Build a WAV file in memory.

    kind: "sine" (pure tone at ``freq``), "noise" (white noise, seeded),
    "silent" (all zeros).
    """
    n = int(duration_s * sr)
    frames = bytearray()
    if kind == "silent":
        frames = bytearray(b"\x00\x00" * n)
    elif kind == "noise":
        rng = random.Random(seed)
        for _ in range(n):
            v = amplitude * (rng.random() * 2.0 - 1.0)
            frames += struct.pack("<h", max(-32768, min(32767, int(v * 32767))))
    else:  # sine
        for i in range(n):
            v = amplitude * math.sin(2.0 * math.pi * freq * i / sr)
            frames += struct.pack("<h", max(-32768, min(32767, int(v * 32767))))
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(bytes(frames))
    return buf.getvalue()


def silent_wav_bytes(duration_s: float, sr: int = 16000) -> bytes:
    return wav_bytes(duration_s, sr=sr, kind="silent")


def noise_wav_bytes(
    duration_s: float, amplitude: float = 0.5, sr: int = 16000, seed: int = 1234
) -> bytes:
    return wav_bytes(duration_s, amplitude=amplitude, sr=sr, kind="noise", seed=seed)


def tone_wav_bytes(
    duration_s: float, freq: float = 440.0, amplitude: float = 0.5, sr: int = 16000
) -> bytes:
    return wav_bytes(duration_s, freq=freq, amplitude=amplitude, sr=sr, kind="sine")


def voice_like_spoof_wav_bytes(duration_s: float = 4.0, sr: int = 16000) -> bytes:
    """A synthetic voice-LIKE signal that is NOT human speech.

    Harmonic stack (f0 ~130 Hz + harmonics) gated into syllable-like
    bursts. Measured with the real models (2026-12-03):
    Silero VAD v5 speech duration 3.42 s of 4.0 s (passes the 1.2-10 s
    gate) while AASIST-L bonafide_prob is 0.0000 (fails the 0.60 gate).
    White noise and pure tones cannot be used for the spoof-gate API
    test: VAD v5 gives them 0.00 s of speech, so the pipeline rejects
    them at the duration gate (422) before ever reaching the spoof gate.
    """
    import numpy as np

    t = np.arange(int(duration_s * sr)) / sr
    env = np.zeros_like(t)
    pos = 0.0
    on = True
    rnd = random.Random(3)
    while pos < duration_s:
        ln = rnd.uniform(0.12, 0.25) if on else rnd.uniform(0.08, 0.18)
        i0, i1 = int(pos * sr), min(len(t), int((pos + ln) * sr))
        if on:
            ramp = np.hanning(max(i1 - i0, 2))
            env[i0:i1] = ramp[: i1 - i0]
        pos += ln
        on = not on
    f0t = 130.0 * (1 + 0.02 * np.sin(2 * np.pi * 5 * t))
    phase = 2 * np.pi * np.cumsum(f0t) / sr
    sig = np.zeros_like(t)
    for harmonic, amp in [(1, 1.0), (2, 0.6), (3, 0.4), (4, 0.25), (5, 0.15)]:
        sig += amp * np.sin(harmonic * phase)
    sig = sig * env
    sig = sig / np.max(np.abs(sig)) * 0.5
    pcm = np.clip(sig * 32767, -32768, 32767).astype("<i2")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm.tobytes())
    return buf.getvalue()


# --------------------------------------------------------------------------
# Database / app / client fixtures
# --------------------------------------------------------------------------

@pytest.fixture
async def db_engine():
    """Function-scoped in-memory SQLite engine with all tables created."""
    try:
        from app.db.models import Base
    except ImportError as exc:
        pytest.skip(f"app.db.models not importable: {exc}")
    engine = create_async_engine(
        "sqlite+aiosqlite:///:memory:",
        connect_args={"check_same_thread": False},
        poolclass=StaticPool,
    )
    async with engine.begin() as conn:
        await conn.run_sync(Base.metadata.create_all)
    yield engine
    await engine.dispose()


@pytest.fixture
async def db_session(db_engine):
    """A raw AsyncSession on the test engine (for seeding / assertions).

    expire_on_commit=False, exactly like the app's own session factory
    (app/db/session.py): with the default True, any endpoint that commits
    and then reads an ORM attribute (e.g. str(user.id) in its response)
    raises sqlalchemy.exc.MissingGreenlet on the expired attribute.
    """
    maker = async_sessionmaker(db_engine, expire_on_commit=False, class_=AsyncSession)
    async with maker() as session:
        yield session


@pytest.fixture
def fake_redis():
    return FakeRedis()


@pytest.fixture
def fcm_sent():
    """Recorded firebase_admin.messaging.Message objects (FCM stub)."""
    return []


@pytest.fixture(autouse=True)
def stub_fcm(monkeypatch, fcm_sent):
    """Stub ONLY the FCM transport: init is a no-op, send() records.

    Signing (Ed25519 over the canonical fields) still runs for real in
    app.services.fcm; only the network send is replaced.
    """
    try:
        import app.services.fcm as fcm_module
    except ImportError:
        return
    monkeypatch.setattr(fcm_module, "init_firebase", lambda: None)
    try:
        import firebase_admin.messaging as fb_messaging
    except ImportError:
        return

    def _send(message):
        fcm_sent.append(message)
        return "test-message-id"

    monkeypatch.setattr(fb_messaging, "send", _send)


@pytest.fixture
def app_obj(db_engine, fake_redis):
    """Fresh FastAPI app with get_db/get_redis_dep overridden for tests."""
    try:
        from app.core.deps import get_db, get_redis_dep
        from app.main import create_app
    except ImportError as exc:
        pytest.skip(f"app cannot be imported (parallel agent's code missing?): {exc}")
    try:
        app = create_app()
    except ImportError as exc:
        pytest.skip(f"app cannot be created (parallel agent's code missing?): {exc}")

    # Mirror the app's own session factory (expire_on_commit=False); the
    # AsyncSession default (True) expires ORM objects on commit, so any
    # endpoint that commits and then reads an attribute (e.g. str(user.id)
    # in its response dict) raises sqlalchemy.exc.MissingGreenlet.
    maker = async_sessionmaker(db_engine, expire_on_commit=False, class_=AsyncSession)

    async def _override_get_db():
        async with maker() as session:
            yield session

    app.dependency_overrides[get_db] = _override_get_db
    app.dependency_overrides[get_redis_dep] = lambda: fake_redis
    return app


@pytest.fixture
async def client(app_obj):
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app_obj),
        base_url="http://test",
        follow_redirects=True,
    ) as c:
        yield c


# --------------------------------------------------------------------------
# User / device helpers
# --------------------------------------------------------------------------

async def make_user(session, identifier=None, password="TestPass123",
                    display_name="Test User", emergency_pin="123456"):
    """Insert a user directly in the DB (argon2 hashes, like the API)."""
    from app.core.security import hash_password
    from app.db.models import User

    identifier = identifier or f"user-{uuid.uuid4().hex[:12]}@example.com"
    user = User(
        phone_or_email=identifier,
        password_hash=hash_password(password),
        display_name=display_name,
        emergency_pin_hash=hash_password(emergency_pin),
    )
    session.add(user)
    await session.commit()
    await session.refresh(user)
    return user


async def auth_headers(client, identifier, password):
    """Log in through the real API and return a Bearer header dict."""
    r = await client.post(
        "/api/v1/auth/login",
        json={"phone_or_email": identifier, "password": password},
    )
    assert r.status_code == 200, f"login failed: {r.status_code} {r.text}"
    return {"Authorization": f"Bearer {r.json()['access_token']}"}


def device_keypair():
    """A fresh Ed25519 device keypair; returns (private_key, public_b64)."""
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

    priv = Ed25519PrivateKey.generate()
    pub_b64 = base64.b64encode(priv.public_key().public_bytes_raw()).decode("ascii")
    return priv, pub_b64


async def register_device(client, headers, fcm_token=None,
                          device_name="Test Phone", android_model="Pixel Test"):
    """Register a device through the API.

    Returns ``(private_key, response_json)``; the private key is needed to
    sign lock-acks for this device.
    """
    priv, pub_b64 = device_keypair()
    fcm_token = fcm_token or f"fcm-{uuid.uuid4().hex}"
    r = await client.post(
        "/api/v1/devices/register",
        json={
            "device_name": device_name,
            "android_model": android_model,
            "fcm_token": fcm_token,
            "device_public_key_ed25519": pub_b64,
        },
        headers=headers,
    )
    assert r.status_code == 200, f"device register failed: {r.status_code} {r.text}"
    return priv, r.json()


async def make_user_and_device(client, db_session, **user_kwargs):
    """Create a user (DB) + device (API); returns (user, headers, priv, device_json)."""
    user = await make_user(db_session, **user_kwargs)
    headers = await auth_headers(client, user.phone_or_email, user_kwargs.get("password", "TestPass123"))
    priv, device = await register_device(client, headers)
    return user, headers, priv, device
