"""Remote voice-lock pipeline: the four verification gates.

Gate order: challenge validity -> signal quality -> anti-spoof ->
phrase match -> speaker match -> signed FCM lock dispatch.

Audio is processed in RAM only and never written to disk.

Concurrency design (R2 §5 — the event loop must never block on ML):
- All CPU work (audio decode, VAD, AASIST-L, Whisper, CAM++) runs in
  the BOUNDED ``_ML_EXECUTOR`` thread pool via ``loop.run_in_executor``.
  The pool is fixed-size (see ``_ML_MAX_WORKERS``); there is no
  unbounded thread/process delegation anywhere in this module.
- At most ``_PIPELINE_MAX_CONCURRENT`` verify pipelines run at once.
  A further request waits up to ``_PIPELINE_ACQUIRE_TIMEOUT_S`` and is
  then rejected cleanly with 429 SERVER_BUSY (same 429 style as the
  Redis rate limits) — requests never pile up unboundedly, and a
  rejected request never consumes its challenge (the semaphore is
  acquired before any challenge/DB work).
- Whisper is the heaviest model: its own asyncio semaphore
  (``_WHISPER_SEMAPHORE``, count 1) admits at most one transcription
  at a time. A second ASR step waits (without holding an executor
  worker) up to ``_WHISPER_ACQUIRE_TIMEOUT_S``, then 429 SERVER_BUSY.
  ``persian_asr.transcribe`` additionally enforces the bound with a
  threading semaphore for any direct sync caller.
- DB boundary: the AsyncSession never crosses into a worker thread.
  Every DB read the ML steps need (voiceprint row, centroid bytes,
  device thresholds) is extracted on the event loop BEFORE the
  executor call, and every DB write happens AFTER it returns, on the
  loop. Only plain data (numpy arrays, floats, strings) enters a
  worker thread.
- Per-gate timing: one summary log line per verify (see the wrapper).
"""

import asyncio
import json
import logging
import os
import secrets
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager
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
    send_lock_command_async,
    sign_lock_command,
)
from app.db.models import Device, LockEvent, User, Voiceprint
from app.ml.anti_spoof import get_anti_spoof
from app.ml.audio_io import decode_audio_bytes, rms_energy
from app.ml.persian_asr import get_asr, phrase_check
from app.ml.speaker_verifier import SpeakerVerifier, get_verifier
from app.ml.vad import get_vad

logger = logging.getLogger(__name__)

# --- Bounded concurrency (R2 §5) -----------------------------------------
#
# Executor size: one worker per CPU, capped at 4. The models are
# singletons shared by all workers, so a worker's extra memory is
# mostly activations, not model weights; the cap keeps the process
# well inside the HF Space / 8 GB VM budget. On the HF free tier
# (2 vCPU) this is 2 workers; on this 4-CPU dev VM it is 4. There is
# deliberately no unbounded pool and no asyncio.to_thread (which
# would use the default executor).
_ML_MAX_WORKERS = max(1, min(4, os.cpu_count() or 1))
_ML_EXECUTOR = ThreadPoolExecutor(
    max_workers=_ML_MAX_WORKERS, thread_name_prefix="sedalock-ml"
)

# At most 2 verify pipelines at once: each can hold a worker for the
# whole Whisper transcription (seconds), so more than 2 would queue
# behind the Whisper bound anyway and only add memory pressure.
_PIPELINE_MAX_CONCURRENT = 2
_PIPELINE_SEMAPHORE = asyncio.Semaphore(_PIPELINE_MAX_CONCURRENT)
# A request waits at most this long for a pipeline slot before a
# clean 429 (challenge untouched — see the wrapper).
_PIPELINE_ACQUIRE_TIMEOUT_S = 5.0

# Whisper admits one transcription at a time (see module docstring).
_WHISPER_MAX_CONCURRENT = 1
_WHISPER_SEMAPHORE = asyncio.Semaphore(_WHISPER_MAX_CONCURRENT)
# Whisper on a <=10 s clip takes seconds on CPU; 60 s covers a slow
# cold transcription plus queueing behind the one in-flight run.
_WHISPER_ACQUIRE_TIMEOUT_S = 60.0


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


# --- Synchronous ML workers (run ONLY in _ML_EXECUTOR) -------------------
#
# Each resolves its lazy singleton inside the worker thread, so even
# the first-load cost (ONNX session / CTranslate2 model construction)
# never blocks the event loop. They take and return plain data only —
# never an AsyncSession or any other async DB object (see module
# docstring: DB boundary).
def _decode_audio(audio_bytes: bytes, filename: str | None) -> np.ndarray:
    return decode_audio_bytes(audio_bytes, filename)


def _vad_speech_duration(samples: np.ndarray) -> float:
    return get_vad().speech_duration(samples)


def _spoof_bonafide_prob(samples: np.ndarray) -> float:
    return get_anti_spoof().bonafide_prob(samples)


def _transcribe(samples: np.ndarray) -> str:
    return get_asr().transcribe(samples)


def _extract_embedding(samples: np.ndarray) -> np.ndarray:
    return get_verifier().extract_embedding(samples)


async def _run_in_ml_executor(func, *args):
    """Run a blocking ML call in the bounded pool, off the event loop."""
    loop = asyncio.get_running_loop()
    return await loop.run_in_executor(_ML_EXECUTOR, func, *args)


@asynccontextmanager
async def _whisper_gate():
    """Admit one Whisper transcription at a time.

    The wait happens on the event loop (no executor worker is held
    while waiting). On timeout the request is rejected cleanly with
    429 SERVER_BUSY, matching the Redis rate-limit error style.
    """
    try:
        async with asyncio.timeout(_WHISPER_ACQUIRE_TIMEOUT_S):
            async with _WHISPER_SEMAPHORE:
                yield
    except TimeoutError:
        raise ApiError(
            429,
            "SERVER_BUSY",
            "سرور در حال حاضر مشغول است؛ لطفاً چند ثانیه دیگر تلاش کنید",
        ) from None


async def warm_up_models() -> bool:
    """Load every ML model once, off the event loop.

    Called at startup (see app.main.lifespan). A model whose files are
    not present yet (HF Space: models arrive in the background on
    first boot) is NOT downloaded and does not fail startup: its
    ModelNotAvailable is logged and the model stays lazy — the first
    real request will load it then, exactly as before. Returns True
    only when the CAM++ verifier loaded with the expected 192-dim
    output (the ml_ready signal the health endpoint reports).
    """
    loaded: dict[str, str] = {}
    for name, loader in (
        ("vad", get_vad),
        ("anti_spoof", get_anti_spoof),
        ("asr", get_asr),
        ("speaker_verifier", get_verifier),
    ):
        try:
            await _run_in_ml_executor(loader)
            loaded[name] = "loaded"
        except ModelNotAvailable:
            loaded[name] = "not-present-yet"
            logger.warning(
                "Warm-up: %s model not present yet; will load lazily "
                "on first use",
                name,
            )
        except Exception:
            loaded[name] = "failed"
            logger.exception("Warm-up: %s model failed to load", name)
    logger.info("ML warm-up finished: %s", loaded)
    try:
        verifier = get_verifier()
        return verifier.dim == 192
    except ModelNotAvailable:
        return False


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
    """Verify a voice challenge and dispatch the lock (gates 1-4).

    Concurrency wrapper around :func:`_run_verify_and_lock`: bounds
    concurrent pipelines (429 SERVER_BUSY past the wait) and logs one
    per-request timing summary (VAD / anti-spoof / ASR / speaker /
    FCM milliseconds) so the backend cost of each gate is measurable.
    Gate order, thresholds, fail-closed behaviour and API responses
    are unchanged — see the inner function.
    """
    try:
        async with asyncio.timeout(_PIPELINE_ACQUIRE_TIMEOUT_S):
            await _PIPELINE_SEMAPHORE.acquire()
    except TimeoutError:
        raise ApiError(
            429,
            "SERVER_BUSY",
            "سرور در حال حاضر مشغول است؛ لطفاً چند ثانیه دیگر تلاش کنید",
        ) from None
    timings: dict[str, float] = {}
    started = time.perf_counter()
    outcome = "LOCK_DISPATCHED"
    try:
        return await _run_verify_and_lock(
            db=db,
            redis=redis,
            user=user,
            device=device,
            challenge_id=challenge_id,
            audio_bytes=audio_bytes,
            filename=filename,
            client_ip=client_ip,
            timings=timings,
        )
    except ApiError as exc:
        outcome = exc.error_code
        raise
    finally:
        _PIPELINE_SEMAPHORE.release()
        total_ms = (time.perf_counter() - started) * 1000

        def _ms(name: str) -> str:
            value = timings.get(name)
            return f"{value:.1f}" if value is not None else "-"

        logger.info(
            "verify timings outcome=%s total_ms=%.1f decode_ms=%s "
            "vad_ms=%s spoof_ms=%s asr_ms=%s speaker_ms=%s fcm_ms=%s",
            outcome,
            total_ms,
            _ms("decode_ms"),
            _ms("vad_ms"),
            _ms("spoof_ms"),
            _ms("asr_ms"),
            _ms("speaker_ms"),
            _ms("fcm_ms"),
        )


async def _run_verify_and_lock(
    *,
    db: AsyncSession,
    redis,
    user: User,
    device: Device,
    challenge_id: str,
    audio_bytes: bytes,
    filename: str | None,
    client_ip: str | None,
    timings: dict[str, float],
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
        # Audio decode is blocking CPU work (soundfile / resample, or
        # an ffmpeg subprocess) — off the event loop.
        t0 = time.perf_counter()
        samples = await _run_in_ml_executor(_decode_audio, audio_bytes, filename)
        timings["decode_ms"] = (time.perf_counter() - t0) * 1000
        rms = rms_energy(samples)
        if rms < 0.01:
            # No event row: no LockEvent outcome enum value fits a
            # signal-quality rejection.
            raise ApiError(422, "AUDIO_TOO_QUIET", "انرژی صدا خیلی کم است")
        t0 = time.perf_counter()
        duration = await _run_in_ml_executor(_vad_speech_duration, samples)
        timings["vad_ms"] = (time.perf_counter() - t0) * 1000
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
            t0 = time.perf_counter()
            prob = await _run_in_ml_executor(_spoof_bonafide_prob, samples)
            timings["spoof_ms"] = (time.perf_counter() - t0) * 1000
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
        # Whisper runs under its own semaphore (one at a time); the
        # wait holds no executor worker.
        t0 = time.perf_counter()
        async with _whisper_gate():
            transcript = await _run_in_ml_executor(_transcribe, samples)
        timings["asr_ms"] = (time.perf_counter() - t0) * 1000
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
        # DB boundary: the centroid is read from the ORM row HERE, on
        # the event loop, and only the plain float list crosses into
        # the worker thread. The session never leaves the loop.
        try:
            stored_centroid = read_voiceprint_centroid(vp)
        except ValueError as exc:
            # Encrypted without a key, undecryptable, or empty: fail closed.
            raise ApiError(
                503,
                "VOICEPRINT_UNREADABLE",
                "اثر صدا قابل خواندن نیست؛ لطفاً دوباره ثبت‌نام کنید",
            ) from exc
        similarity_threshold = device.similarity_threshold
        t0 = time.perf_counter()
        emb = await _run_in_ml_executor(_extract_embedding, samples)
        timings["speaker_ms"] = (time.perf_counter() - t0) * 1000
        cosine = SpeakerVerifier.cosine_similarity(
            emb, np.asarray(stored_centroid, dtype=np.float32)
        )
        if cosine < similarity_threshold:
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
        # The send runs in the bounded FCM pool (fcm.py) — the loop is
        # not blocked while the HTTPS request is in flight — but it is
        # still awaited here, so delivery semantics are unchanged.
        t0 = time.perf_counter()
        await send_lock_command_async(
            fcm_token=device.fcm_token, fields=fields, signature=sig
        )
        timings["fcm_ms"] = (time.perf_counter() - t0) * 1000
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
