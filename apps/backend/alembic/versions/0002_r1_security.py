"""R1 security: voiceprint encryption column, audit log, event index.

Revision ID: 0002
Revises: 0001
Create Date: 2026-12-04

- ``voiceprints.centroid_encrypted`` (Text, nullable): Fernet ciphertext
  of the centroid when SEDALOCK_VOICEPRINT_ENCRYPTION_KEY_B64 is set;
  then ``centroid_embedding`` is NULL. See app/core/voiceprint_crypto.py.
- ``voiceprints.centroid_embedding`` becomes nullable so an
  encrypted-only row is legal. Plaintext rows are untouched.
- ``audit_log`` table: append-only trail for sensitive actions
  (VOICEPRINT_DELETED). Never purged by the retention job.
- ``ix_lock_events_created_at`` index: the retention purge filters on
  ``lock_events.created_at``.

Rollback (downgrade): drops the index, the audit_log table, and the
centroid_encrypted column, and restores centroid_embedding NOT NULL.
Downgrade REQUIRES that no encrypted-only voiceprint exists (its
plaintext would be lost): re-sync or delete such voiceprints first.
The downgrade asserts this and refuses otherwise.
"""

import sqlalchemy as sa
from alembic import op
from pgvector.sqlalchemy import Vector

revision = "0002"
down_revision = "0001"
branch_labels = None
depends_on = None


def _embedding_type(bind):
    if bind.dialect.name == "postgresql":
        return Vector(192)
    return sa.JSON()


def upgrade() -> None:
    bind = op.get_bind()
    op.create_table(
        "audit_log",
        sa.Column("id", sa.Uuid(), nullable=False),
        sa.Column("user_id", sa.Uuid(), nullable=False),
        sa.Column("action", sa.String(length=64), nullable=False),
        sa.Column("subject_type", sa.String(length=32), nullable=True),
        sa.Column("subject_id", sa.String(length=64), nullable=True),
        sa.Column("detail", sa.Text(), nullable=True),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            server_default=sa.text("now()"),
            nullable=True,
        ),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"]),
        sa.PrimaryKeyConstraint("id"),
    )
    op.add_column(
        "voiceprints", sa.Column("centroid_encrypted", sa.Text(), nullable=True)
    )
    if bind.dialect.name == "postgresql":
        op.alter_column(
            "voiceprints",
            "centroid_embedding",
            existing_type=Vector(192),
            nullable=True,
        )
    else:
        with op.batch_alter_table("voiceprints", recreate="always") as batch_op:
            batch_op.alter_column(
                "centroid_embedding",
                existing_type=sa.JSON(),
                nullable=True,
            )
    op.create_index(
        "ix_lock_events_created_at", "lock_events", ["created_at"]
    )


def downgrade() -> None:
    bind = op.get_bind()
    # Refuse to drop the ciphertext column while an encrypted-only
    # voiceprint exists -- its centroid would be unrecoverable.
    encrypted_only = bind.execute(
        sa.text(
            "SELECT COUNT(*) FROM voiceprints "
            "WHERE centroid_encrypted IS NOT NULL "
            "AND centroid_embedding IS NULL"
        )
    ).scalar()
    if encrypted_only:
        raise RuntimeError(
            f"downgrade refused: {encrypted_only} voiceprint(s) store "
            "only an encrypted centroid. Re-sync or delete them first."
        )
    op.drop_index("ix_lock_events_created_at", table_name="lock_events")
    if bind.dialect.name == "postgresql":
        op.alter_column(
            "voiceprints",
            "centroid_embedding",
            existing_type=Vector(192),
            nullable=False,
        )
    else:
        with op.batch_alter_table("voiceprints", recreate="always") as batch_op:
            batch_op.alter_column(
                "centroid_embedding",
                existing_type=sa.JSON(),
                nullable=False,
            )
    op.drop_column("voiceprints", "centroid_encrypted")
    op.drop_table("audit_log")
