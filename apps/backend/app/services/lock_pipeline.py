"""Remote voice-lock pipeline: the four verification gates.

Gate order: challenge validity -> signal quality -> anti-spoof ->
phrase match -> speaker match -> signed FCM lock dispatch.

Audio is processed in RAM only and never written to disk.
"""

import json
import secrets
import time
import uuid
from dataclasses import dataclass

import numpy as np
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.config import settings
from app.core.errors import ApiError, ModelNotAvailable
from app.core.rate_limit import (
    check_lock_rate_limit,
    clear_lock_failures,
    record_failed_lock_attempt,
)
from app.core.voiceprint_crypto import read_voiceprint_centroid
from app.services.fcm import (
    build_lock_command_fields,
    send_lock_command,
    sign_lock_command,
)
from app.db.models import Device, LockEvent, User, Voiceprint
from app.ml.anti_spoof import get_anti_spoof
from app.ml.audio_io import decode_audio_bytes, rms_energy
from app.ml.persian_asr import get_asr, phrase_check
from app.ml.speaker_verifier import SpeakerVerifier, get_verifier
from app.ml.vad import get_vad


@dataclass
class LockDispatchResult:
    event: LockEvent
    command_id: str
    issued_at_ms: int


async def _log_event(
    db: AsyncSession,
    *,
    user_id,
    device_id,
    trigger_source: str,
    outcome: str,
    cosine_score: float | None = None,
    spoof_bonafide_prob: float | None = None,
    asr_transcript_fa: str | None = None,
    challenge_matched: bool | None = None,
    client_ip: str | None = None,
) -> LockEvent:
    event = LockEvent(
        user_id=user_id,
        device_id=device_id,
        trigger_source=trigger_source,
        outcome=outcome,
        cosine_score=cosine_score,
        spoof_bonafide_prob=spoof_bonafide_prob,
        asr_transcript_fa=asr_transcript_fa,
        challenge_matched=challenge_matched,
        client_ip=client_ip,
    )
    db.add(event)
    await db.commit()
    await db.refresh(event)
    return event


async def run_verify_and_lock(
    *,
    db: AsyncSession,
    redis,
    user: User,
    device: Device,
    challenge_id: str,
    audio_bytes: bytes,
    filename: str | None,
    client_ip: str | None,
) -> LockDispatchResult:
    # Gate 1: challenge validity. getdel consumes the challenge so it can
    # only be attempted once.
    raw = await redis.getdel(f"challenge:{challenge_id}")
    challenge: dict | None = None
    if raw is not None:
        try:
            challenge = json.loads(raw.decode() if isinstance(raw, bytes) else raw)
        except (ValueError, UnicodeDecodeError):
            challenge = None
    if (
        challenge is None
        or challenge.get("user_id") != str(user.id)
        or challenge.get("device_id") != str(device.id)
    ):
        await _log_event(
            db,
            user_id=user.id,
            device_id=device.id,
            trigger_source="remote_voice",
            outcome="EXPIRED",
            challenge_matched=False,
            client_ip=client_ip,
        )
        raise ApiError(410, "CHALLENGE_EXPIRED", "عبارت چالشی منقضی شده است")

    await check_lock_rate_limit(redis, str(device.id))

    # Voiceprint compatibility is a precondition, checked before any ML
    # work: a centroid recorded under a different speaker model must
    # never be scored against embeddings from the current model. The
    # voiceprint still records its model_version at sync/enroll time;
    # this is where an incompatible one is rejected (409, re-enroll).
    vp = (
        await db.execute(select(Voiceprint).where(Voiceprint.user_id == user.id))
    ).scalar_one_or_none()
    if vp is not None and vp.model_version != settings.speaker_model_version:
        await _log_event(
            db,
            user_id=user.id,
            device_id=device.id,
            trigger_source="remote_voice",
            outcome="REJECTED_MODEL_MISMATCH",
            challenge_matched=True,
            client_ip=client_ip,
        )
        raise ApiError(
            409,
            "VOICEPRINT_MODEL_MISMATCH",
            "اثر صدا با مدل فعلی سازگار نیست؛ لطفاً دوباره ثبت‌نام صوتی کنید",
        )

    samples = None
    emb = None
    try:
        samples = decode_audio_bytes(audio_bytes, filename)
        rms = rms_energy(samples)
        if rms < 0.01:
            # No event row: no LockEvent outcome enum value fits a
            # signal-quality rejection.
            raise ApiError(422, "AUDIO_TOO_QUIET", "انرژی صدا خیلی کم است")
        duration = get_vad().speech_duration(samples)
        if not (1.2 <= duration <= 10.0):
            # No event row: no LockEvent outcome enum value fits a
            # signal-quality rejection.
            raise ApiError(
                422,
                "AUDIO_DURATION_INVALID",
                "مدت گفتار باید بین ۱٫۲ تا ۱۰ ثانیه باشد",
            )

        # Gate 2: anti-spoof. A missing/unavailable model fails closed
        # with the explicit 503 ANTI_SPOOF_UNAVAILABLE (never a pass,
        # never a silent skip); no event row is written for an
        # unavailable model. (R1 Worker D.)
        try:
            prob = get_anti_spoof().bonafide_prob(samples)
        except ModelNotAvailable as exc:
            raise ApiError(
                503,
                "ANTI_SPOOF_UNAVAILABLE",
                "بررسی ضدجعل در دسترس نیست؛ قفل انجام نشد",
            ) from exc
        if prob < settings.anti_spoof_threshold:
            await _log_event(
                db,
                user_id=user.id,
                device_id=device.id,
                trigger_source="remote_voice",
                outcome="REJECTED_SPOOF",
                spoof_bonafide_prob=float(prob),
                challenge_matched=True,
                client_ip=client_ip,
            )
            await record_failed_lock_attempt(redis, str(device.id))
            raise ApiError(
                403, "REJECTED_SPOOF", "صدا به‌عنوان صدای جعلی تشخیص داده شد"
            )

        # Gate 3: challenge-phrase match via Persian ASR. ASR proves the
        # phrase was SPOKEN; it proves nothing about WHO spoke it —
        # speaker identity is gate 4 only (CAM++ cosine). The gate is the
        # R1 combined check (persian_asr.phrase_check): F1 similarity +
        # word presence + token order must ALL clear their floors. The
        # 0.80 similarity floor alone is NOT a hard truth (see
        # persian_asr.py: thresholds NOT_VALIDATED on broad data).
        transcript = get_asr().transcribe(samples)
        check = phrase_check(transcript, challenge["challenge_text_fa"])
        if not check.passed:
            await _log_event(
                db,
                user_id=user.id,
                device_id=device.id,
                trigger_source="remote_voice",
                outcome="REJECTED_PHRASE",
                spoof_bonafide_prob=float(prob),
                asr_transcript_fa=transcript,
                challenge_matched=False,
                client_ip=client_ip,
            )
            await record_failed_lock_attempt(redis, str(device.id))
            raise ApiError(
                403,
                "REJECTED_PHRASE",
                "عبارت خوانده‌شده با چالش مطابقت ندارد",
                details={
                    "similarity": round(check.similarity, 4),
                    "word_presence": round(check.word_presence, 4),
                    "order_score": round(check.order_score, 4),
                    "missing_words": check.missing_words,
                },
            )

        # Gate 4: speaker match against the enrolled voiceprint centroid.
        # (vp was already loaded by the compatibility pre-check above.)
        if vp is None:
            raise ApiError(409, "VOICEPRINT_NOT_ENROLLED", "اثر صدا ثبت نشده است")
        try:
            stored_centroid = read_voiceprint_centroid(vp)
        except ValueError as exc:
            # Encrypted without a key, undecryptable, or empty: fail closed.
            raise ApiError(
                503,
                "VOICEPRINT_UNREADABLE",
                "اثر صدا قابل خواندن نیست؛ لطفاً دوباره ثبت‌نام کنید",
            ) from exc
        emb = get_verifier().extract_embedding(samples)
        cosine = SpeakerVerifier.cosine_similarity(
            emb, np.asarray(stored_centroid, dtype=np.float32)
        )
        if cosine < device.similarity_threshold:
            await _log_event(
                db,
                user_id=user.id,
                device_id=device.id,
                trigger_source="remote_voice",
                outcome="REJECTED_SPEAKER",
                cosine_score=float(cosine),
                spoof_bonafide_prob=float(prob),
                asr_transcript_fa=transcript,
                challenge_matched=True,
                client_ip=client_ip,
            )
            await record_failed_lock_attempt(redis, str(device.id))
            raise ApiError(
                403, "REJECTED_SPEAKER", "صدا با اثر صدای مالک مطابقت ندارد"
            )

        # All gates passed: dispatch a signed lock command over FCM.
        await clear_lock_failures(redis, str(device.id))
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
        # FCMNotConfigured propagates (503). LOCK_DISPATCHED is only logged
        # after the send succeeds, so a failed send leaves no success row.
        send_lock_command(fcm_token=device.fcm_token, fields=fields, signature=sig)
        event = await _log_event(
            db,
            user_id=user.id,
            device_id=device.id,
            trigger_source="remote_voice",
            outcome="LOCK_DISPATCHED",
            cosine_score=float(cosine),
            spoof_bonafide_prob=float(prob),
            asr_transcript_fa=transcript,
            challenge_matched=True,
            client_ip=client_ip,
        )
        return LockDispatchResult(event=event, command_id=command_id, issued_at_ms=issued)

    finally:
        # Best-effort wipe of raw audio samples and the extracted
        # embedding after processing. The request bytes object itself
        # is immutable CPython bytes and cannot be wiped; it is dropped
        # with the frame. Transcript strings are immutable too and are
        # only ever stored per the retention policy.
        if samples is not None:
            try:
                samples.fill(0)
            except Exception:
                pass
        if emb is not None:
            try:
                emb.fill(0)
            except Exception:
                pass