"""Remote-lock API: challenge issuance, voice verify-and-lock, PIN fallback."""

import json
import secrets
import time
import uuid
from uuid import UUID

from fastapi import APIRouter, Depends, File, Form, Request, UploadFile
from pydantic import BaseModel
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.config import settings
from app.core.deps import get_current_user, get_db, get_redis_dep
from app.core.errors import ApiError
from app.core.rate_limit import (
    check_pin_rate_limit,
    clear_pin_failures,
    record_failed_pin_attempt,
)
from app.core.security import verify_password
from app.db.models import Device, User
from app.ml.challenge import generate_challenge
from app.services.fcm import (
    build_lock_command_fields,
    send_lock_command_async,
    sign_lock_command,
)
from app.services.lock_pipeline import _log_event, run_verify_and_lock

router = APIRouter(prefix="/remote-lock")

# Bytes per read() call while streaming an uploaded file (see
# _read_bounded_upload). 256 KiB keeps peak extra memory small while
# the upload is being bounded.
_UPLOAD_CHUNK_SIZE = 256 * 1024


async def _read_bounded_upload(audio: UploadFile, cap_bytes: int) -> bytes:
    """Read an uploaded file in bounded chunks, enforcing a hard cap.

    Neither the Content-Length header nor UploadFile.size can be
    trusted (both may be absent or wrong), so the stream itself is
    measured: as soon as the accumulated bytes exceed ``cap_bytes``
    the read aborts with 413 AUDIO_TOO_LARGE and no further bytes are
    pulled into memory. The cap is settings.max_audio_upload_mb.
    """
    data = bytearray()
    while True:
        chunk = await audio.read(_UPLOAD_CHUNK_SIZE)
        if not chunk:
            break
        data += chunk
        if len(data) > cap_bytes:
            raise ApiError(413, "AUDIO_TOO_LARGE", "فایل صوتی خیلی بزرگ است")
    return bytes(data)


class ChallengeIn(BaseModel):
    device_id: UUID


class EmergencyPinIn(BaseModel):
    device_id: UUID
    password: str
    emergency_pin: str


async def _get_owned_device(
    db: AsyncSession, *, user_id, device_id: UUID
) -> Device:
    device = (
        await db.execute(
            select(Device).where(
                Device.id == device_id, Device.user_id == user_id
            )
        )
    ).scalar_one_or_none()
    if device is None:
        raise ApiError(404, "DEVICE_NOT_FOUND", "دستگاه یافت نشد")
    # Device trust: a remote-lock command is accepted only for a device
    # that completed registration, i.e. presented an Ed25519 public key
    # the server can verify lock-acks against. A row without a key (e.g.
    # created out of band, or from before registration) can never prove
    # it executed the command, so it is not a trusted lock target.
    if not device.device_public_key_ed25519:
        raise ApiError(
            403,
            "DEVICE_NOT_TRUSTED",
            "دستگاه هنوز ثبت نشده است؛ اول دستگاه را ثبت کنید",
        )
    return device


@router.post("/challenge")
async def create_challenge(
    payload: ChallengeIn,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
    redis=Depends(get_redis_dep),
):
    device = await _get_owned_device(db, user_id=user.id, device_id=payload.device_id)
    challenge = generate_challenge()
    await redis.set(
        f"challenge:{challenge['challenge_id']}",
        json.dumps(
            {
                "user_id": str(user.id),
                "device_id": str(device.id),
                "challenge_text_fa": challenge["challenge_text_fa"],
                "nonce": challenge["nonce"],
                "status": "PENDING",
            }
        ),
        ex=settings.challenge_ttl_seconds,
    )
    return {
        "challenge_id": challenge["challenge_id"],
        "challenge_text_fa": challenge["challenge_text_fa"],
        "nonce": challenge["nonce"],
        "expires_in_seconds": settings.challenge_ttl_seconds,
    }


@router.post("/verify-and-lock")
async def verify_and_lock(
    request: Request,
    challenge_id: str = Form(...),
    device_id: UUID = Form(...),
    audio: UploadFile = File(...),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
    redis=Depends(get_redis_dep),
):
    if audio.size and audio.size > settings.max_audio_upload_mb * 1024 * 1024:
        raise ApiError(413, "AUDIO_TOO_LARGE", "فایل صوتی خیلی بزرگ است")
    device = await _get_owned_device(db, user_id=user.id, device_id=device_id)
    # Bounded stream read: the cap is enforced on the bytes actually
    # received, not on the (possibly absent/wrong) declared size.
    data = await _read_bounded_upload(
        audio, settings.max_audio_upload_mb * 1024 * 1024
    )
    result = await run_verify_and_lock(
        db=db,
        redis=redis,
        user=user,
        device=device,
        challenge_id=challenge_id,
        audio_bytes=data,
        filename=audio.filename,
        client_ip=request.client.host if request.client else None,
    )
    return {
        "outcome": "LOCK_DISPATCHED",
        "command_id": result.command_id,
        "device_id": str(device.id),
        "event_id": str(result.event.id),
        "issued_at_ms": result.issued_at_ms,
    }


@router.post("/emergency-pin")
async def emergency_pin(
    payload: EmergencyPinIn,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
    redis=Depends(get_redis_dep),
):
    device = await _get_owned_device(
        db, user_id=user.id, device_id=payload.device_id
    )
    # The PIN is rate-limited on its own counter (see rate_limit.py):
    # it stays usable during a voice-lock lockout, but repeated wrong
    # PINs lock the PIN path itself. It is NOT an unlimited master key.
    await check_pin_rate_limit(redis, str(user.id), str(device.id))
    try:
        password_ok = verify_password(user.password_hash, payload.password)
    except Exception:
        password_ok = False
    try:
        pin_ok = verify_password(user.emergency_pin_hash, payload.emergency_pin)
    except Exception:
        pin_ok = False
    if not password_ok or not pin_ok:
        await record_failed_pin_attempt(redis, str(user.id), str(device.id))
        raise ApiError(
            401,
            "INVALID_CREDENTIALS",
            "رمز عبور یا پین اضطراری نادرست است",
        )
    await clear_pin_failures(redis, str(user.id), str(device.id))
    # NOTE: no voice-lock rate-limit check on this path -- the emergency
    # PIN stays usable during a voice-lock lockout by design. The PIN
    # only dispatches a lock; it grants no token, no voiceprint access,
    # and it cannot bypass voice auth anywhere else (this is its only
    # path: grep for "emergency_pin" finds no other use).
    command_id = uuid.uuid4().hex
    nonce = secrets.token_hex(32)
    issued = int(time.time() * 1000)
    fields = build_lock_command_fields(
        device_id=str(device.id),
        command_id=command_id,
        issued_at_ms=issued,
        nonce_hex=nonce,
        lock_mode=device.lock_mode,
    )
    sig = sign_lock_command(fields)
    # Non-blocking FCM send (bounded pool in fcm.py); delivery
    # semantics unchanged — still awaited before the event is logged.
    await send_lock_command_async(
        fcm_token=device.fcm_token, fields=fields, signature=sig
    )
    event = await _log_event(
        db,
        user_id=user.id,
        device_id=device.id,
        trigger_source="remote_pin_fallback",
        outcome="LOCK_DISPATCHED",
        challenge_matched=None,
        client_ip=None,
    )
    return {
        "outcome": "LOCK_DISPATCHED",
        "command_id": command_id,
        "device_id": str(device.id),
        "event_id": str(event.id),
        "issued_at_ms": issued,
    }
