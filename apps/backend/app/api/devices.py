"""Device API: registration, settings, and lock acknowledgement.

Lock-ack uses device-signature auth (Ed25519), not JWT.

NOTE: the lock_events schema has no command_id column by design (§3.1), so
the ack is matched to the latest LOCK_DISPATCHED event for the device; the
command_id is still cryptographically bound in the verified signature.
"""

import uuid
from datetime import datetime, timezone
from typing import Literal
from uuid import UUID

from fastapi import APIRouter, Depends
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.config import settings
from app.core.deps import get_current_user, get_db
from app.core.errors import ApiError
from app.core.security import get_server_public_key_b64, verify_canonical_signature
from app.db.models import Device, LockEvent, User

router = APIRouter(prefix="/devices")


class DeviceRegisterIn(BaseModel):
    device_name: str
    android_model: str
    fcm_token: str
    device_public_key_ed25519: str


class DeviceSettingsPatch(BaseModel):
    fcm_token: str | None = None
    lock_mode: Literal["device_admin", "accessibility"] | None = None
    similarity_threshold: float | None = Field(default=None, ge=0.50, le=0.85)
    is_armed: bool | None = None


class LockAckIn(BaseModel):
    command_id: str
    locked_at_epoch_ms: int
    lock_method_used: str
    signature_ed25519: str


def _device_summary(device: Device) -> dict:
    return {
        "device_id": str(device.id),
        "device_name": device.device_name,
        "android_model": device.android_model,
        "fcm_token": device.fcm_token,
        "lock_mode": device.lock_mode,
        "similarity_threshold": device.similarity_threshold,
        "is_armed": device.is_armed,
        "last_seen_at": device.last_seen_at,
        "created_at": device.created_at,
    }


@router.post("/register")
async def register_device(
    body: DeviceRegisterIn,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
):
    result = await db.execute(
        select(Device).where(
            Device.user_id == user.id, Device.fcm_token == body.fcm_token
        )
    )
    device = result.scalar_one_or_none()
    now = datetime.now(timezone.utc)
    if device is not None:
        device.device_name = body.device_name
        device.android_model = body.android_model
        device.device_public_key_ed25519 = body.device_public_key_ed25519
        device.last_seen_at = now
    else:
        device = Device(
            user_id=user.id,
            device_name=body.device_name,
            android_model=body.android_model,
            fcm_token=body.fcm_token,
            device_public_key_ed25519=body.device_public_key_ed25519,
            server_signing_kid=settings.server_signing_kid,
            last_seen_at=now,
        )
        db.add(device)
    await db.commit()
    await db.refresh(device)
    return {
        "device_id": str(device.id),
        "server_public_key_ed25519": get_server_public_key_b64(),
        "server_signing_kid": settings.server_signing_kid,
    }


@router.patch("/{device_id}/settings")
async def update_device_settings(
    device_id: UUID,
    body: DeviceSettingsPatch,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
):
    result = await db.execute(
        select(Device).where(Device.id == device_id, Device.user_id == user.id)
    )
    device = result.scalar_one_or_none()
    if device is None:
        raise ApiError(404, "DEVICE_NOT_FOUND", "دستگاه یافت نشد")
    for field, value in body.model_dump(exclude_unset=True).items():
        setattr(device, field, value)
    await db.commit()
    await db.refresh(device)
    return _device_summary(device)


@router.post("/{device_id}/lock-ack")
async def lock_ack(
    device_id: UUID,
    body: LockAckIn,
    db: AsyncSession = Depends(get_db),
):
    result = await db.execute(select(Device).where(Device.id == device_id))
    device = result.scalar_one_or_none()
    if device is None:
        raise ApiError(404, "DEVICE_NOT_FOUND", "دستگاه یافت نشد")
    canonical_fields = {
        "command_id": body.command_id,
        "device_id": str(device_id),
        "locked_at_epoch_ms": str(body.locked_at_epoch_ms),
        "lock_method_used": body.lock_method_used,
    }
    if not device.device_public_key_ed25519 or not verify_canonical_signature(
        canonical_fields,
        body.signature_ed25519,
        device.device_public_key_ed25519,
    ):
        raise ApiError(401, "INVALID_DEVICE_SIGNATURE", "امضای دستگاه نامعتبر است")
    result = await db.execute(
        select(LockEvent)
        .where(
            LockEvent.device_id == device_id,
            LockEvent.outcome == "LOCK_DISPATCHED",
        )
        .order_by(LockEvent.created_at.desc())
        .limit(1)
    )
    event = result.scalar_one_or_none()
    if event is None:
        raise ApiError(404, "EVENT_NOT_FOUND", "رویداد قفل متناظر یافت نشد")
    event.outcome = "LOCK_ACKED"
    await db.commit()
    return {
        "device_id": str(device_id),
        "command_id": body.command_id,
        "outcome": "LOCK_ACKED",
    }
