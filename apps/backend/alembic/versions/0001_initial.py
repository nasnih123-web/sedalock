"""Initial schema: users, devices, voiceprints, lock_events.

Revision ID: 0001
Revises:
Create Date: 2026-12-03
"""

import sqlalchemy as sa
from alembic import op
from pgvector.sqlalchemy import Vector
from sqlalchemy.dialects import postgresql

revision = "0001"
down_revision = None
branch_labels = None
depends_on = None


def _embedding_type(bind):
    if bind.dialect.name == "postgresql":
        return Vector(192)
    return sa.JSON()


def upgrade() -> None:
    bind = op.get_bind()
    is_postgres = bind.dialect.name == "postgresql"
    if is_postgres:
        op.execute("CREATE EXTENSION IF NOT EXISTS vector")

    op.create_table(
        "users",
        sa.Column("id", sa.Uuid(), nullable=False),
        sa.Column("phone_or_email", sa.String(length=255), nullable=False),
        sa.Column("password_hash", sa.Text(), nullable=False),
        sa.Column("display_name", sa.String(length=120), nullable=False),
        sa.Column("emergency_pin_hash", sa.Text(), nullable=False),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            server_default=sa.text("now()"),
            nullable=True,
        ),
        sa.PrimaryKeyConstraint("id"),
        sa.UniqueConstraint("phone_or_email"),
    )
    op.create_table(
        "devices",
        sa.Column("id", sa.Uuid(), nullable=False),
        sa.Column("user_id", sa.Uuid(), nullable=False),
        sa.Column("device_name", sa.String(length=120), nullable=True),
        sa.Column("android_model", sa.String(length=120), nullable=True),
        sa.Column("fcm_token", sa.Text(), nullable=True),
        sa.Column("device_public_key_ed25519", sa.Text(), nullable=True),
        sa.Column("server_signing_kid", sa.String(length=64), nullable=True),
        sa.Column("lock_mode", sa.String(length=32), nullable=True),
        sa.Column("similarity_threshold", sa.Float(), nullable=True),
        sa.Column("is_armed", sa.Boolean(), nullable=True),
        sa.Column(
            "last_seen_at",
            sa.DateTime(timezone=True),
            server_default=sa.text("now()"),
            nullable=True,
        ),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            server_default=sa.text("now()"),
            nullable=True,
        ),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"], ondelete="CASCADE"),
        sa.PrimaryKeyConstraint("id"),
    )
    op.create_table(
        "voiceprints",
        sa.Column("id", sa.Uuid(), nullable=False),
        sa.Column("user_id", sa.Uuid(), nullable=False),
        sa.Column(
            "model_version",
            sa.String(length=80),
            nullable=True,
        ),
        sa.Column("centroid_embedding", _embedding_type(bind), nullable=False),
        sa.Column("intra_speaker_std", sa.Float(), nullable=False),
        sa.Column("sample_count", sa.SmallInteger(), nullable=False),
        sa.Column(
            "custom_local_phrase_fa", sa.String(length=120), nullable=True
        ),
        sa.Column(
            "updated_at",
            sa.DateTime(timezone=True),
            server_default=sa.text("now()"),
            nullable=True,
        ),
        sa.CheckConstraint(
            "sample_count >= 3 AND sample_count <= 10", name="ck_sample_count_range"
        ),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"], ondelete="CASCADE"),
        sa.PrimaryKeyConstraint("id"),
        sa.UniqueConstraint("user_id"),
    )
    op.create_table(
        "lock_events",
        sa.Column("id", sa.Uuid(), nullable=False),
        sa.Column("user_id", sa.Uuid(), nullable=False),
        sa.Column("device_id", sa.Uuid(), nullable=False),
        sa.Column("trigger_source", sa.String(length=32), nullable=True),
        sa.Column("cosine_score", sa.Float(), nullable=True),
        sa.Column("spoof_bonafide_prob", sa.Float(), nullable=True),
        sa.Column("asr_transcript_fa", sa.Text(), nullable=True),
        sa.Column("challenge_matched", sa.Boolean(), nullable=True),
        sa.Column("outcome", sa.String(length=32), nullable=True),
        sa.Column("client_ip", sa.String(length=45), nullable=True),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            server_default=sa.text("now()"),
            nullable=True,
        ),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"]),
        sa.ForeignKeyConstraint(["device_id"], ["devices.id"]),
        sa.PrimaryKeyConstraint("id"),
    )

    if is_postgres:
        op.create_index(
            "idx_voiceprints_hnsw",
            "voiceprints",
            ["centroid_embedding"],
            postgresql_using="hnsw",
            postgresql_ops={"centroid_embedding": "vector_cosine_ops"},
        )


def downgrade() -> None:
    bind = op.get_bind()
    if bind.dialect.name == "postgresql":
        op.drop_index("idx_voiceprints_hnsw", table_name="voiceprints")
    op.drop_table("lock_events")
    op.drop_table("voiceprints")
    op.drop_table("devices")
    op.drop_table("users")
