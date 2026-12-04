"""Authentication and signing primitives.

- Argon2 password hashing (argon2-cffi defaults).
- PyJWT access tokens (HS256).
- Opaque refresh tokens: "{jti}.{secret}" with sha256-hashed secrets.
- Ed25519 server key for canonical-field signatures (device lock-ack).
"""

import base64
import hashlib
import logging
import os
import secrets
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

import jwt
from argon2 import PasswordHasher
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
    Ed25519PublicKey,
)

from app.core.config import settings
from app.core.errors import ApiError  # noqa: F401  (re-exported for callers)

logger = logging.getLogger(__name__)

_password_hasher = PasswordHasher()

_ephemeral_private_key: Ed25519PrivateKey | None = None
# Where the active server key came from: "env" | "file" | "ephemeral".
# "unloaded" until get_server_private_key() has run once.
_key_source: str = "unloaded"


def hash_password(password: str) -> str:
    return _password_hasher.hash(password)


def verify_password(password_hash: str, password: str) -> bool:
    try:
        return _password_hasher.verify(password_hash, password)
    except Exception:
        return False


def create_access_token(user_id: str) -> str:
    now = datetime.now(timezone.utc)
    payload = {
        "sub": user_id,
        "type": "access",
        "jti": str(uuid.uuid4()),
        "exp": now + timedelta(minutes=settings.access_token_expire_minutes),
        "iat": now,
    }
    return jwt.encode(payload, settings.jwt_secret, algorithm=settings.jwt_algorithm)


def create_refresh_token() -> tuple[str, str, str]:
    jti = str(uuid.uuid4())
    family_id = str(uuid.uuid4())
    secret = secrets.token_urlsafe(32)
    token_str = f"{jti}.{secret}"
    return token_str, jti, family_id


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def _read_seed_file(path: Path) -> bytes:
    """Read a 32-byte Ed25519 seed from a file (raw bytes or base64 text)."""
    data = path.read_bytes()
    if len(data) == 32:
        return data
    try:
        seed = base64.b64decode(data.decode("ascii").strip(), validate=True)
    except Exception as exc:
        raise ValueError(
            f"server signing key file {path} must hold 32 raw bytes "
            "or base64 of 32 bytes"
        ) from exc
    if len(seed) != 32:
        raise ValueError(
            f"server signing key file {path} must decode to 32 bytes"
        )
    return seed


def get_server_key_source() -> str:
    """Return where the active server key came from (see _key_source)."""
    return _key_source


def get_server_private_key() -> Ed25519PrivateKey:
    """Load the persistent server Ed25519 key.

    Precedence:
    1. ``SEDALOCK_SERVER_ED25519_PRIVATE_KEY_B64`` (env, base64 32 bytes).
       An env-configured key is NEVER rotated or overwritten by this code.
    2. ``SEDALOCK_SERVER_ED25519_KEY_PATH`` (file). When the file exists
       it is loaded and never overwritten. When the path is set but the
       file does not exist, a key is generated ONCE and persisted there
       (mode 0600) -- never generate-and-forget at runtime.
    3. Ephemeral in-process key -- development/test ONLY. In production
       (``SEDALOCK_ENVIRONMENT=production``) a missing key is a hard
       error instead: a restart must never silently invalidate all
       device trust.
    """
    global _ephemeral_private_key, _key_source
    seed_b64 = settings.server_ed25519_private_key_b64
    if seed_b64:
        seed = base64.b64decode(seed_b64)
        if len(seed) != 32:
            raise ValueError("server_ed25519_private_key_b64 must decode to 32 bytes")
        _key_source = "env"
        return Ed25519PrivateKey.from_private_bytes(seed)
    key_path = settings.server_ed25519_key_path
    if key_path:
        path = Path(key_path)
        if path.is_file():
            _key_source = "file"
            return Ed25519PrivateKey.from_private_bytes(_read_seed_file(path))
        private = Ed25519PrivateKey.generate()
        path.parent.mkdir(parents=True, exist_ok=True)
        try:
            fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        except FileExistsError:
            # Another process created it first: load it, never overwrite.
            _key_source = "file"
            return Ed25519PrivateKey.from_private_bytes(_read_seed_file(path))
        try:
            os.write(fd, private.private_bytes_raw())
        finally:
            os.close(fd)
        logger.info(
            "Generated a persistent server Ed25519 key at %s. "
            "Back it up securely; losing it invalidates device trust.",
            path,
        )
        _key_source = "file"
        return private
    if settings.environment == "production":
        raise RuntimeError(
            "Server Ed25519 key is not configured: set "
            "SEDALOCK_SERVER_ED25519_PRIVATE_KEY_B64 or "
            "SEDALOCK_SERVER_ED25519_KEY_PATH in production. Refusing "
            "to start with an ephemeral key, which would invalidate "
            "all device trust on restart."
        )
    if _ephemeral_private_key is None:
        logger.warning(
            "No server Ed25519 key configured; generating an ephemeral key "
            "for this process only. Set SEDALOCK_SERVER_ED25519_PRIVATE_KEY_B64 "
            "or SEDALOCK_SERVER_ED25519_KEY_PATH for a stable server identity."
        )
        _ephemeral_private_key = Ed25519PrivateKey.generate()
    _key_source = "ephemeral"
    return _ephemeral_private_key


def get_server_public_key_b64() -> str:
    public_key = get_server_private_key().public_key()
    raw = public_key.public_bytes_raw()
    return base64.b64encode(raw).decode("ascii")


def canonical_string(fields: dict[str, str]) -> str:
    return "\n".join(f"{k}={v}" for k, v in sorted(fields.items()))


def sign_canonical_fields(fields: dict[str, str]) -> str:
    message = canonical_string(fields).encode("utf-8")
    signature = get_server_private_key().sign(message)
    return base64.b64encode(signature).decode("ascii")


def verify_canonical_signature(
    fields: dict[str, str], signature_b64: str, public_key_b64: str
) -> bool:
    try:
        public_key = Ed25519PublicKey.from_public_bytes(
            base64.b64decode(public_key_b64)
        )
        signature = base64.b64decode(signature_b64)
        public_key.verify(signature, canonical_string(fields).encode("utf-8"))
        return True
    except Exception:
        return False
