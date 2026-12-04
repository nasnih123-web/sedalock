"""Voiceprint enrollment: five WAV samples -> speaker centroid.

Audio is processed in RAM only and never written to disk. Sample arrays
and embeddings are zeroed in a finally block after use.
"""

import gc
import io
import itertools

import numpy as np
import soundfile as sf
from fastapi import APIRouter, Depends, File, Form, UploadFile
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.config import settings
from app.core.deps import get_current_user, get_db
from app.core.errors import ApiError
from app.core.voiceprint_crypto import (
    centroid_encryption_enabled,
    store_voiceprint_centroid,
)
from app.db.models import User, Voiceprint
from app.ml.audio_io import decode_audio_bytes, rms_energy
from app.ml.speaker_verifier import SpeakerVerifier, get_verifier

router = APIRouter(prefix="/voiceprint")

# Single source of truth for the speaker model version; the native client
# stamps the same string (ServerApi.MODEL_VERSION / ModelManager).
MODEL_VERSION = settings.speaker_model_version
REQUIRED_SAMPLES = 5
MIN_PAIRWISE_COSINE = 0.55
MIN_DURATION_S = 1.5
MAX_DURATION_S = 6.0
# R1 (Worker D): per-sample signal floor, same 0.01 RMS as the verify
# gate (lock_pipeline.py). Each sample is validated INDEPENDENTLY on
# its own (format, duration, RMS) before any embedding is computed.
# NOTE: no VAD speech-duration check is applied here on purpose —
# measured 2026-12-04, the genuine fixtures have VAD speech durations
# of 1.024–1.184 s, i.e. BELOW the 1.2 s verify gate, so a VAD check
# would reject genuine enrollment samples.
MIN_SAMPLE_RMS = 0.01


@router.post("/enroll-audio")
async def enroll_audio(
    files: list[UploadFile] = File(...),
    custom_local_phrase_fa: str = Form("گوشی قفل شو"),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
):
    if len(files) != REQUIRED_SAMPLES:
        raise ApiError(
            422, "ENROLL_AUDIO_INVALID", "دقیقاً ۵ فایل صوتی لازم است"
        )
    arrays: list[np.ndarray] = []
    embeddings: list[np.ndarray] = []
    try:
        for upload in files:
            data = await upload.read()
            try:
                info = sf.SoundFile(io.BytesIO(data))
            except Exception as exc:
                raise ApiError(
                    422,
                    "ENROLL_AUDIO_INVALID",
                    "هر نمونه باید WAV با ۱۶ کیلوهرتز، تک‌کاناله، PCM16 و مدت ۱٫۵ تا ۶ ثانیه باشد",
                ) from exc
            with info:
                duration = info.frames / 16000
                if (
                    info.format != "WAV"
                    or info.samplerate != 16000
                    or info.channels != 1
                    or info.subtype != "PCM_16"
                    or not (MIN_DURATION_S <= duration <= MAX_DURATION_S)
                ):
                    raise ApiError(
                        422,
                        "ENROLL_AUDIO_INVALID",
                        "هر نمونه باید WAV با ۱۶ کیلوهرتز، تک‌کاناله، PCM16 و مدت ۱٫۵ تا ۶ ثانیه باشد",
                    )
            decoded = decode_audio_bytes(data, filename=upload.filename)
            if rms_energy(decoded) < MIN_SAMPLE_RMS:
                raise ApiError(
                    422,
                    "ENROLL_AUDIO_INVALID",
                    "انرژی یکی از نمونه‌ها خیلی کم است",
                )
            arrays.append(decoded)

        verifier = get_verifier()
        embeddings = [verifier.extract_embedding(a) for a in arrays]
        pairwise_cosines = [
            SpeakerVerifier.cosine_similarity(a, b)
            for a, b in itertools.combinations(embeddings, 2)
        ]
        min_pairwise = min(pairwise_cosines)
        if min_pairwise < MIN_PAIRWISE_COSINE:
            raise ApiError(
                422,
                "INCOHERENT_SAMPLES",
                "نمونه‌های صدا با هم سازگار نیستند",
            )
        centroid = np.mean(np.stack(embeddings), axis=0)
        centroid_norm = float(np.linalg.norm(centroid))
        if centroid_norm == 0:
            raise ApiError(422, "EMPTY_EMBEDDING", "بردار صدا خالی است")
        centroid = (centroid / centroid_norm).astype(np.float32)
        intra_speaker_std = float(np.std(pairwise_cosines))

        voiceprint = (
            await db.execute(
                select(Voiceprint).where(Voiceprint.user_id == user.id)
            )
        ).scalar_one_or_none()
        if voiceprint is None:
            voiceprint = Voiceprint(user_id=user.id)
            db.add(voiceprint)
        store_voiceprint_centroid(voiceprint, centroid.tolist())
        voiceprint.model_version = MODEL_VERSION
        voiceprint.sample_count = REQUIRED_SAMPLES
        voiceprint.custom_local_phrase_fa = custom_local_phrase_fa
        if hasattr(Voiceprint, "intra_speaker_std"):
            voiceprint.intra_speaker_std = intra_speaker_std
        await db.commit()

        return {
            "model_version": MODEL_VERSION,
            "sample_count": REQUIRED_SAMPLES,
            "intra_speaker_std": intra_speaker_std,
            "centroid_norm": float(np.linalg.norm(centroid)),
            "centroid_encrypted": centroid_encryption_enabled(),
            # Disclosure (also the API contract for clients to show at
            # enrollment): the 5 raw audio samples are sent to this
            # server, processed in RAM only, and never written to disk
            # or stored in the database -- only the speaker embedding
            # (centroid) is stored. The voiceprint can be deleted at
            # any time via DELETE /api/v1/voiceprint; the emergency PIN
            # remains available as the no-biometrics fallback.
            "privacy_notice": (
                "نمونه‌های صوتی ثبت‌نام به سرور ارسال و فقط در حافظه "
                "(RAM) پردازش می‌شوند؛ صدای خام هرگز روی دیسک نوشته "
                "نمی‌شود و در پایگاه‌داده ذخیره نمی‌شود. فقط بردار اثر "
                "صدا ذخیره می‌شود و با DELETE /api/v1/voiceprint در هر "
                "زمان قابل حذف است."
            ),
            "audio_storage": "memory_only",
        }
    finally:
        for arr in arrays:
            try:
                arr.fill(0)
            except Exception:
                pass
        for emb in embeddings:
            try:
                emb.fill(0)
            except Exception:
                pass
        arrays.clear()
        embeddings.clear()
        del arrays
        del embeddings
        gc.collect()
