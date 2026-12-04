"""Lock-events history API."""

from uuid import UUID

from fastapi import APIRouter, Depends, Query
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.deps import get_current_user, get_db
from app.core.errors import ApiError
from app.db.models import Device, LockEvent, User

router = APIRouter(prefix="/events")


@router.get("/")
async def list_events(
    device_id: UUID,
    limit: int = Query(30, ge=1, le=100),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
):
    result = await db.execute(
        select(Device).where(Device.id == device_id, Device.user_id == user.id)
    )
    device = result.scalar_one_or_none()
    if device is None:
        raise ApiError(404, "DEVICE_NOT_FOUND", "دستگاه یافت نشد")
    result = await db.execute(
        select(LockEvent)
        .where(LockEvent.device_id == device_id)
        .order_by(LockEvent.created_at.desc())
        .limit(limit)
    )
    events = result.scalars().all()
    return {
        "device_id": str(device_id),
        "events": [
            {
                "id": str(event.id),
                "trigger_source": event.trigger_source,
                "cosine_score": event.cosine_score,
                "spoof_bonafide_prob": event.spoof_bonafide_prob,
                "asr_transcript_fa": event.asr_transcript_fa,
                "challenge_matched": event.challenge_matched,
                "outcome": event.outcome,
                "created_at": event.created_at,
            }
            for event in events
        ],
    }
