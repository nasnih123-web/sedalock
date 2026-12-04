"""SQLAlchemy models."""

import uuid

import numpy as np
from pgvector.sqlalchemy import Vector
from sqlalchemy import (
    JSON,
    Boolean,
    CheckConstraint,
    Column,
    DateTime,
    Float,
    ForeignKey,
    SmallInteger,
    String,
    Text,
    TypeDecorator,
    Uuid,
    func,
)
from sqlalchemy.orm import declarative_base

Base = declarative_base()


class EmbeddingVector(TypeDecorator):
    """192-dim embedding: pgvector Vector on PostgreSQL, JSON elsewhere."""

    impl = JSON
    cache_ok = True

    def __init__(self, dim: int = 192, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.dim = dim

    def load_dialect_impl(self, dialect):
        if dialect.name == "postgresql":
            return dialect.type_descriptor(Vector(self.dim))
        return dialect.type_descriptor(JSON())

    def process_bind_param(self, value, dialect):
        if value is None:
            return None
        if isinstance(value, np.ndarray):
            return value.tolist()
        return value

    def process_result_value(self, value, dialect):
        return value


class User(Base):
    __tablename__ = "users"

    id = Column(Uuid, primary_key=True, default=uuid.uuid4)
    phone_or_email = Column(String(255), unique=True, nullable=False)
    password_hash = Column(Text, nullable=False)
    display_name = Column(String(120), nullable=False)
    emergency_pin_hash = Column(Text, nullable=False)
    created_at = Column(DateTime(timezone=True), server_default=func.now())


class Device(Base):
    __tablename__ = "devices"

    id = Column(Uuid, primary_key=True, default=uuid.uuid4)
    user_id = Column(
        Uuid, ForeignKey("users.id", ondelete="CASCADE"), nullable=False
    )
    device_name = Column(String(120))
    android_model = Column(String(120))
    fcm_token = Column(Text)
    device_public_key_ed25519 = Column(Text)
    server_signing_kid = Column(String(64))
    lock_mode = Column(String(32), default="device_admin")
    similarity_threshold = Column(Float, default=0.65)
    is_armed = Column(Boolean, default=True)
    last_seen_at = Column(DateTime(timezone=True), server_default=func.now())
    created_at = Column(DateTime(timezone=True), server_default=func.now())


class Voiceprint(Base):
    __tablename__ = "voiceprints"

    id = Column(Uuid, primary_key=True, default=uuid.uuid4)
    user_id = Column(
        Uuid, ForeignKey("users.id", ondelete="CASCADE"), unique=True, nullable=False
    )
    model_version = Column(
        String(80), default="3dspeaker_campplus_zh_en_16k_v1"
    )
    centroid_embedding = Column(EmbeddingVector(192), nullable=True)
    # Fernet ciphertext of the centroid (JSON list of 192 floats) when
    # SEDALOCK_VOICEPRINT_ENCRYPTION_KEY_B64 is configured; then
    # centroid_embedding is NULL. See app/core/voiceprint_crypto.py.
    centroid_encrypted = Column(Text, nullable=True)
    intra_speaker_std = Column(Float, nullable=False)
    sample_count = Column(
        SmallInteger,
        CheckConstraint("sample_count >= 3 AND sample_count <= 10"),
        nullable=False,
    )
    custom_local_phrase_fa = Column(String(120), default="گوشی قفل شو")
    updated_at = Column(
        DateTime(timezone=True), server_default=func.now(), onupdate=func.now()
    )


class LockEvent(Base):
    __tablename__ = "lock_events"

    id = Column(Uuid, primary_key=True, default=uuid.uuid4)
    user_id = Column(Uuid, ForeignKey("users.id"), nullable=False)
    device_id = Column(Uuid, ForeignKey("devices.id"), nullable=False)
    trigger_source = Column(String(32))
    cosine_score = Column(Float, nullable=True)
    spoof_bonafide_prob = Column(Float, nullable=True)
    asr_transcript_fa = Column(Text, nullable=True)
    challenge_matched = Column(Boolean, nullable=True)
    outcome = Column(String(32))
    client_ip = Column(String(45), nullable=True)
    created_at = Column(DateTime(timezone=True), server_default=func.now())


class AuditLog(Base):
    """Append-only audit trail for sensitive account actions.

    Used for deletions (e.g. VOICEPRINT_DELETED) and other actions that
    must leave a record even after the subject row is gone. Rows are
    never deleted by the retention purge (see app/services/retention.py).
    """

    __tablename__ = "audit_log"

    id = Column(Uuid, primary_key=True, default=uuid.uuid4)
    user_id = Column(Uuid, ForeignKey("users.id"), nullable=False)
    action = Column(String(64), nullable=False)
    subject_type = Column(String(32), nullable=True)
    subject_id = Column(String(64), nullable=True)
    detail = Column(Text, nullable=True)
    created_at = Column(DateTime(timezone=True), server_default=func.now())
