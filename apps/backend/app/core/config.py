"""Application configuration (pydantic-settings)."""

import logging
from pathlib import Path

from pydantic import field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

logger = logging.getLogger(__name__)

# Backend package root: app/core/config.py -> app/core -> app -> backend root.
BACKEND_ROOT = Path(__file__).resolve().parent.parent.parent


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_prefix="SEDALOCK_", env_file=".env")

    environment: str = "development"
    database_url: str = "postgresql+asyncpg://sedalock:sedalock@localhost:5432/sedalock"
    redis_url: str = "redis://localhost:6379/0"
    jwt_secret: str = "CHANGE_ME_IN_PRODUCTION"
    jwt_algorithm: str = "HS256"
    access_token_expire_minutes: int = 15
    refresh_token_expire_days: int = 7
    server_ed25519_private_key_b64: str = ""
    # Optional path to a file holding the 32-byte Ed25519 seed (raw bytes
    # or base64 text). When set and the file does not exist, the server
    # generates a key ONCE and persists it there (mode 0600); when set and
    # the file exists, it is loaded, never overwritten. Takes effect only
    # when server_ed25519_private_key_b64 is empty. Env:
    # SEDALOCK_SERVER_ED25519_KEY_PATH (e.g. /data/server_signing_key.bin).
    server_ed25519_key_path: str = ""
    server_signing_kid: str = "sedalock-server-1"
    # Speaker-embedding model version stamped on voiceprints and enforced
    # at verify time. Must match the native client's MODEL_VERSION.
    speaker_model_version: str = "3dspeaker_campplus_zh_en_16k_v1"
    # Optional base64 of a 32-byte key for at-rest encryption of voiceprint
    # centroids (Fernet). When empty, centroids are stored as today
    # (plaintext vector/JSON) and a warning is logged; when set, new
    # voiceprints store only ciphertext. Env:
    # SEDALOCK_VOICEPRINT_ENCRYPTION_KEY_B64.
    voiceprint_encryption_key_b64: str = ""
    firebase_credentials_path: str = ""
    # Outbound email (Resend HTTPS API) for password reset. When the key
    # or the sender is empty, request-reset still returns its generic
    # response but no email is sent and no token is left usable (fail
    # closed). Env: SEDALOCK_RESEND_API_KEY / SEDALOCK_EMAIL_FROM.
    # The sender must be a verified sender/domain in Resend.
    resend_api_key: str = ""
    email_from: str = ""
    # Public base URL for the reset link, e.g. https://sedalock.app. When
    # empty the reset email carries only the code the user pastes into
    # the app. Env: SEDALOCK_APP_BASE_URL.
    app_base_url: str = ""
    password_reset_token_ttl_seconds: int = 900
    password_reset_max_requests_per_hour: int = 5
    password_reset_max_requests_per_ip_per_hour: int = 20
    anti_spoof_threshold: float = 0.60
    anti_spoof_fail_closed: bool = True
    challenge_ttl_seconds: int = 45
    lock_command_valid_ms: int = 90_000
    max_failed_lock_attempts: int = 3
    failed_lock_window_seconds: int = 120
    lockout_seconds: int = 300
    # Emergency-PIN attempt limits (separate from the voice-lock lockout:
    # the PIN stays usable during a voice lockout, but NOT unlimited --
    # 5 failed PIN attempts in 15 min lock the PIN path for 15 min).
    pin_max_attempts: int = 5
    pin_window_seconds: int = 900
    pin_lockout_seconds: int = 900
    # Retention: lock events are deleted after this many days; ASR
    # transcripts inside retained events are redacted (set to NULL) after
    # this many days. See app/services/retention.py.
    event_retention_days: int = 90
    transcript_retention_days: int = 30
    model_dir: Path = Path("app/ml/models")
    whisper_model: str = "large-v3-turbo"
    whisper_device: str = "cpu"
    whisper_compute_type: str = "int8"
    max_audio_upload_mb: int = 10

    @field_validator("model_dir", mode="before")
    @classmethod
    def _resolve_model_dir(cls, value):
        path = Path(value)
        if path.is_absolute():
            return path
        return BACKEND_ROOT / path


settings = Settings()

if settings.jwt_secret == "CHANGE_ME_IN_PRODUCTION":
    logger.warning(
        "jwt_secret is still the default value; set SEDALOCK_JWT_SECRET in production"
    )
