"""Retention policy for lock events and ASR transcripts.

Policy (configurable via settings, defaults in app/core/config.py):
- ``event_retention_days`` (default 90): lock_events rows older than
  this are DELETED.
- ``transcript_retention_days`` (default 30, must be <= the event
  window): the ``asr_transcript_fa`` text inside still-retained events
  older than this is redacted (set to NULL). Transcripts are the most
  sensitive event field -- what the user said -- so they live shorter
  than the event metadata (scores/outcomes).

The ``audit_log`` table is NEVER purged by this module: deletion audit
records must outlive the rows they describe.

There is intentionally NO HTTP endpoint for the purge: no admin role
exists in this codebase, and an unauthenticated/weakly-guarded purge
endpoint would be a data-destruction primitive. Operators run it as a
scheduled job / CLI:

    cd apps/backend
    .venv/bin/python -m app.services.retention
    .venv/bin/python -m app.services.retention --event-days 90 --transcript-days 30

Alembic migration 0002 adds the ``ix_lock_events_created_at`` index
the purge filters on.
"""

import argparse
import asyncio
from datetime import datetime, timedelta, timezone

from sqlalchemy import delete, update

from app.core.config import settings
from app.db.models import LockEvent
from app.db.session import async_session


async def purge_expired_events(
    session,
    *,
    event_retention_days: int | None = None,
    transcript_retention_days: int | None = None,
) -> dict[str, int]:
    """Delete expired events and redact expired transcripts.

    Returns {"events_deleted": n, "transcripts_redacted": n}.
    """
    event_days = (
        settings.event_retention_days
        if event_retention_days is None
        else event_retention_days
    )
    transcript_days = (
        settings.transcript_retention_days
        if transcript_retention_days is None
        else transcript_retention_days
    )
    if transcript_days > event_days:
        raise ValueError(
            "transcript_retention_days must not exceed event_retention_days"
        )
    now = datetime.now(timezone.utc)
    event_cutoff = now - timedelta(days=event_days)
    transcript_cutoff = now - timedelta(days=transcript_days)

    redacted = (
        await session.execute(
            update(LockEvent)
            .where(
                LockEvent.created_at < transcript_cutoff,
                LockEvent.created_at >= event_cutoff,
                LockEvent.asr_transcript_fa.is_not(None),
            )
            .values(asr_transcript_fa=None)
        )
    ).rowcount
    deleted = (
        await session.execute(
            delete(LockEvent).where(LockEvent.created_at < event_cutoff)
        )
    ).rowcount
    await session.commit()
    return {"events_deleted": deleted, "transcripts_redacted": redacted}


async def _run_cli(event_days: int, transcript_days: int) -> None:
    async with async_session() as session:
        result = await purge_expired_events(
            session,
            event_retention_days=event_days,
            transcript_retention_days=transcript_days,
        )
    print(
        f"retention purge: deleted {result['events_deleted']} events, "
        f"redacted {result['transcripts_redacted']} transcripts"
    )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--event-days",
        type=int,
        default=settings.event_retention_days,
    )
    parser.add_argument(
        "--transcript-days",
        type=int,
        default=settings.transcript_retention_days,
    )
    args = parser.parse_args()
    asyncio.run(_run_cli(args.event_days, args.transcript_days))


if __name__ == "__main__":
    main()
