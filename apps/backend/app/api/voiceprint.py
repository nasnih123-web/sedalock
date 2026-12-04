"""Voiceprint sync API (server-side centroid received from the client).

The enroll-audio endpoint lives in app/api/voiceprint_enroll.py (another
agent's file) and is not created here.
"""

import numpy as np
from fastapi import APIRouter, Depends
from pydantic import BaseModel, Field, field_validator
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.deps import get_current_user, get_db
from app.core.errors import ApiError
from app.core.voiceprint_crypto import (
    centroid_encryption_enabled,
    store_voiceprint_centroid,
)
from app.db.models import AuditLog, User, Voiceprint

router = APIRouter(prefix="/voiceprint")


class VoiceprintSyncIn(BaseModel):
    model_version: str
    centroid_embedding: list[float]
    intra_speaker_std: float
    sample_count: int = Field(ge=3, le=10)
    custom_local_phrase_fa: str

    @field_validator("centroid_embedding")
    @classmethod
    def _validate_length(cls, value: list[float]) -> list[float]:
        if len(value) != 192:
            raise ValueError("centroid_embedding must contain exactly 192 values")
        return value


@router.post("/sync")
async def sync_voiceprint(
    body: VoiceprintSyncIn,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
):
    embedding = np.array(body.centroid_embedding, dtype=np.float64)
    norm = float(np.linalg.norm(embedding))
    if not (0.99 <= norm <= 1.01):
        raise ApiError(
            422, "NORM_OUT_OF_RANGE", "نرم بردار باید بین ۰٫۹۹ و ۱٫۰۱ باشد"
        )
    result = await db.execute(
        select(Voiceprint).where(Voiceprint.user_id == user.id)
    )
    voiceprint = result.scalar_one_or_none()
    if voiceprint is not None:
        voiceprint.model_version = body.model_version
        store_voiceprint_centroid(voiceprint, body.centroid_embedding)
        voiceprint.intra_speaker_std = body.intra_speaker_std
        voiceprint.sample_count = body.sample_count
        voiceprint.custom_local_phrase_fa = body.custom_local_phrase_fa
    else:
        voiceprint = Voiceprint(
            user_id=user.id,
            model_version=body.model_version,
            intra_speaker_std=body.intra_speaker_std,
            sample_count=body.sample_count,
            custom_local_phrase_fa=body.custom_local_phrase_fa,
        )
        store_voiceprint_centroid(voiceprint, body.centroid_embedding)
        db.add(voiceprint)
    await db.commit()
    await db.refresh(voiceprint)
    return {
        "user_id": str(user.id),
        "model_version": voiceprint.model_version,
        "sample_count": voiceprint.sample_count,
        "centroid_encrypted": centroid_encryption_enabled(),
        "updated_at": voiceprint.updated_at,
    }


@router.delete("")
async def delete_voiceprint(
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
):
    """Delete the caller's voiceprint (server copy) for good.

    Removes the centroid row (plaintext and/or ciphertext) and writes an
    append-only audit record (``VOICEPRINT_DELETED`` in ``audit_log``)
    so the deletion itself is traceable after the template is gone.
    This is the no-biometrics path: after deletion the account can still
    lock remotely with the emergency PIN, but voice verify-and-lock
    returns VOICEPRINT_NOT_ENROLLED until the user re-enrolls.
    """
    result = await db.execute(
        select(Voiceprint).where(Voiceprint.user_id == user.id)
    )
    voiceprint = result.scalar_one_or_none()
    if voiceprint is None:
        raise ApiError(404, "VOICEPRINT_NOT_FOUND", "اثر صدا ثبت نشده است")
    model_version = voiceprint.model_version
    await db.delete(voiceprint)
    db.add(
        AuditLog(
            user_id=user.id,
            action="VOICEPRINT_DELETED",
            subject_type="voiceprint",
            subject_id=str(user.id),
            detail=(
                "user-requested deletion of server voiceprint "
                f"(model_version={model_version}); centroid removed"
            ),
        )
    )
    await db.commit()
    return {"deleted": True, "user_id": str(user.id)}
