"""verify-and-lock gate tests (4-gate pipeline).

Gate order in the pipeline: challenge validity -> RMS -> VAD duration ->
anti-spoof -> ASR phrase -> speaker cosine -> signed FCM dispatch.

Every test uses the REAL pipeline and REAL models; a test that needs a
model or fixture that is absent is SKIPPED with a clear reason.
"""

import json

import numpy as np
import pytest
from sqlalchemy import select

from tests.conftest import (
    FIXTURES_DIR,
    make_user_and_device,
    mem_available_gb,
    model_exists,
    noise_wav_bytes,
    silent_wav_bytes,
    tone_wav_bytes,
    voice_like_spoof_wav_bytes,
    whisper_available,
)

CAMPPLUS = "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"


async def _new_challenge(client, headers, device_id):
    r = await client.post(
        "/api/v1/remote-lock/challenge",
        json={"device_id": device_id},
        headers=headers,
    )
    assert r.status_code == 200, r.text
    return r.json()["challenge_id"]


async def _verify(client, headers, challenge_id, device_id, audio):
    return await client.post(
        "/api/v1/remote-lock/verify-and-lock",
        data={"challenge_id": challenge_id, "device_id": device_id},
        files={"audio": ("audio.wav", audio, "audio/wav")},
        headers=headers,
    )


async def _latest_event(db_engine, device_id):
    from uuid import UUID

    from sqlalchemy.ext.asyncio import AsyncSession

    from app.db.models import LockEvent

    device_uuid = UUID(device_id) if isinstance(device_id, str) else device_id
    async with AsyncSession(db_engine) as session:
        result = await session.execute(
            select(LockEvent)
            .where(LockEvent.device_id == device_uuid)
            .order_by(LockEvent.created_at.desc())
            .limit(1)
        )
        return result.scalars().first()


async def test_expired_challenge_random_id(client, db_session):
    _, headers, _, device = await make_user_and_device(client, db_session)
    r = await _verify(
        client, headers, "0" * 32, device["device_id"], silent_wav_bytes(2.0)
    )
    assert r.status_code == 410, r.text
    assert r.json()["error_code"] == "CHALLENGE_EXPIRED"


async def test_gate1_rms_silent_audio(client, db_session):
    """Silent audio with a valid challenge -> 422 AUDIO_TOO_QUIET (no models)."""
    _, headers, _, device = await make_user_and_device(client, db_session)
    challenge_id = await _new_challenge(client, headers, device["device_id"])
    r = await _verify(
        client, headers, challenge_id, device["device_id"], silent_wav_bytes(2.0)
    )
    assert r.status_code == 422, r.text
    assert r.json()["error_code"] == "AUDIO_TOO_QUIET"


async def test_gate1_duration_short_loud_noise(client, db_session):
    """0.5 s of loud noise -> 422 AUDIO_DURATION_INVALID (needs silero VAD)."""
    if not model_exists("silero_vad.onnx"):
        pytest.skip("silero_vad.onnx not downloaded; VAD duration gate cannot run")
    _, headers, _, device = await make_user_and_device(client, db_session)
    challenge_id = await _new_challenge(client, headers, device["device_id"])
    r = await _verify(
        client,
        headers,
        challenge_id,
        device["device_id"],
        noise_wav_bytes(0.5, amplitude=0.7),
    )
    assert r.status_code == 422, r.text
    assert r.json()["error_code"] == "AUDIO_DURATION_INVALID"


async def test_gate2_spoof_voice_like_signal(client, db_session, db_engine):
    """Voice-like non-speech -> 403 REJECTED_SPOOF (needs AASIST-L).

    NOTE (measured 2026-12-03): the brief's "4 s of white noise" cannot
    reach the spoof gate at all -- Silero VAD v5 reports 0.00 s of speech
    for white noise (and for pure tones), so the pipeline rejects it at
    the duration gate (422 AUDIO_DURATION_INVALID) first. This test uses
    the synthetic syllabic-harmonics signal instead: VAD v5 reports
    3.42 s of speech (passes) while AASIST-L bonafide_prob is 0.0000
    (fails). The actual bonafide probability is read back from the
    REJECTED_SPOOF event row and included in the failure message.
    """
    if not model_exists("aasist_l.onnx"):
        pytest.skip("aasist_l.onnx not downloaded; anti-spoof gate cannot run")
    _, headers, _, device = await make_user_and_device(client, db_session)
    challenge_id = await _new_challenge(client, headers, device["device_id"])
    r = await _verify(
        client,
        headers,
        challenge_id,
        device["device_id"],
        voice_like_spoof_wav_bytes(4.0),
    )
    event = await _latest_event(db_engine, device["device_id"])
    prob = event.spoof_bonafide_prob if event is not None else None
    assert r.status_code == 403 and r.json().get("error_code") == "REJECTED_SPOOF", (
        f"expected 403 REJECTED_SPOOF, got {r.status_code} {r.text}; "
        f"latest event outcome={event.outcome if event else None} "
        f"bonafide_prob={prob}"
    )


def test_spoof_model_rejects_white_noise():
    """Unit level (real AASIST-L only): white noise scores bonafide < 0.60.

    White noise never reaches the spoof gate through the API (VAD gives
    0.00 s of speech), but the model itself rejects it: measured
    bonafide_prob 0.0047 on 4 s of white noise (2026-12-03).
    """
    if not model_exists("aasist_l.onnx"):
        pytest.skip("aasist_l.onnx not downloaded; anti-spoof model unavailable")
    from app.ml.anti_spoof import get_anti_spoof
    from app.ml.audio_io import decode_audio_bytes

    prob = get_anti_spoof().bonafide_prob(
        decode_audio_bytes(noise_wav_bytes(4.0, amplitude=0.5, seed=99))
    )
    assert prob < 0.60, f"expected AASIST bonafide < 0.60 for white noise, got {prob}"


# --- Gate 4 / full-pass tests (real fixture + real whisper + enough RAM) ---

ENROLL_FIXTURES = [FIXTURES_DIR / f"enroll-{i}.wav" for i in range(1, 6)]
CHALLENGE_FIXTURE = FIXTURES_DIR / "challenge-sample.wav"
CHALLENGE_TEXT_FILE = FIXTURES_DIR / "challenge-sample.txt"


def _fixture_guard():
    """Skip unless the genuine fixture, whisper and RAM are all present."""
    missing = [str(p) for p in ENROLL_FIXTURES + [CHALLENGE_FIXTURE, CHALLENGE_TEXT_FILE] if not p.is_file()]
    if missing:
        pytest.skip(
            "real voice fixture missing: " + ", ".join(missing) +
            " (see test docstring for how to create it)"
        )
    if not whisper_available():
        pytest.skip("whisper-large-v3-turbo not downloaded; ASR gate cannot run")
    mem = mem_available_gb()
    if mem < 2.5:
        pytest.skip(
            f"only {mem:.2f} GiB RAM available; whisper needs >= 2.5 GiB"
        )


def _embed_wav(path):
    from app.ml.audio_io import decode_audio_bytes
    from app.ml.speaker_verifier import get_verifier

    return get_verifier().extract_embedding(decode_audio_bytes(path.read_bytes()))


async def _sync_centroid(client, headers, centroid):
    # R1: the server rejects voiceprints whose model_version differs
    # from the current speaker model, so the fixture sync must stamp
    # the real current version.
    from app.core.config import settings

    r = await client.post(
        "/api/v1/voiceprint/sync",
        json={
            "model_version": settings.speaker_model_version,
            "centroid_embedding": [float(x) for x in centroid],
            "intra_speaker_std": 0.05,
            "sample_count": 5,
            "custom_local_phrase_fa": "گوشی قفل شو",
        },
        headers=headers,
    )
    assert r.status_code == 200, r.text


async def _seed_challenge(fake_redis, user_id, device_id, challenge_text):
    import uuid as _uuid

    challenge_id = _uuid.uuid4().hex
    await fake_redis.set(
        f"challenge:{challenge_id}",
        json.dumps(
            {
                "user_id": str(user_id),
                "device_id": str(device_id),
                "challenge_text_fa": challenge_text,
                "nonce": "ab" * 32,
                "status": "PENDING",
            }
        ),
        ex=45,
    )
    return challenge_id


async def test_gate4_full_pass_genuine_recording(client, db_session, db_engine, fake_redis, fcm_sent):
    """Full 4-gate pass with a genuine recording.

    HOW TO CREATE THE FIXTURE (run once, on a machine with a microphone):
    1. Pick a challenge text, e.g. by calling generate_challenge_text()
       and writing it to tests/fixtures/challenge-sample.txt (one line).
    2. Record the SAME speaker saying 5 short enrollment phrases and save
       them as tests/fixtures/enroll-1.wav .. enroll-5.wav
       (16 kHz mono PCM16 WAV, 1.5-6.0 s each).
    3. Record the SAME speaker saying exactly the text from step 1 and
       save it as tests/fixtures/challenge-sample.wav (same format).
    The test enrolls from the 5 samples (centroid = mean of the real CAM++
    embeddings, synced through the API), seeds a challenge carrying the
    recorded text, then verifies the challenge sample end to end.
    """
    _fixture_guard()
    if not model_exists(CAMPPLUS):
        pytest.skip("CAM++ model file missing; cannot embed enrollment samples")
    user, headers, _, device = await make_user_and_device(client, db_session)

    embeddings = np.stack([_embed_wav(p) for p in ENROLL_FIXTURES])
    centroid = embeddings.mean(axis=0)
    centroid = centroid / np.linalg.norm(centroid)
    await _sync_centroid(client, headers, centroid)

    challenge_text = CHALLENGE_TEXT_FILE.read_text(encoding="utf-8").strip()
    challenge_id = await _seed_challenge(
        fake_redis, user.id, device["device_id"], challenge_text
    )
    r = await _verify(
        client,
        headers,
        challenge_id,
        device["device_id"],
        CHALLENGE_FIXTURE.read_bytes(),
    )
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["outcome"] == "LOCK_DISPATCHED"
    assert data["device_id"] == device["device_id"]
    assert data["command_id"]
    assert data["event_id"]
    assert fcm_sent, "no FCM message was recorded for the dispatched lock"


async def test_gate4_rejected_speaker(client, db_session, db_engine, fake_redis):
    """Genuine challenge recording vs a voiceprint of a DIFFERENT sound.

    The enrolled centroid is the real CAM++ embedding of a synthetic tone
    (a genuinely different "speaker"); the challenge sample is the real
    human recording, so gates 1-3 pass and gate 4 must reject with
    403 REJECTED_SPEAKER. The measured cosine is read back from the
    REJECTED_SPEAKER event row and included in the failure message.
    """
    _fixture_guard()
    if not model_exists(CAMPPLUS):
        pytest.skip("CAM++ model file missing; cannot embed the tone centroid")
    user, headers, _, device = await make_user_and_device(client, db_session)

    from app.ml.audio_io import decode_audio_bytes
    from app.ml.speaker_verifier import get_verifier

    tone_emb = get_verifier().extract_embedding(
        decode_audio_bytes(tone_wav_bytes(2.0, freq=440.0))
    )
    await _sync_centroid(client, headers, tone_emb)

    challenge_text = CHALLENGE_TEXT_FILE.read_text(encoding="utf-8").strip()
    challenge_id = await _seed_challenge(
        fake_redis, user.id, device["device_id"], challenge_text
    )
    r = await _verify(
        client,
        headers,
        challenge_id,
        device["device_id"],
        CHALLENGE_FIXTURE.read_bytes(),
    )
    event = await _latest_event(db_engine, device["device_id"])
    cosine = event.cosine_score if event is not None else None
    assert r.status_code == 403 and r.json().get("error_code") == "REJECTED_SPEAKER", (
        f"expected 403 REJECTED_SPEAKER, got {r.status_code} {r.text}; "
        f"latest event outcome={event.outcome if event else None} "
        f"cosine_score={cosine}"
    )


def test_camplus_two_tones_dissimilar():
    """Real CAM++ model only: embeddings of two structurally different
    synthetic signals must be dissimilar (cosine < 0.65).

    NOTE (measured 2026-12-03): two PURE tones are NOT dissimilar to
    CAM++ -- cosine(220 Hz, 1200 Hz) is 0.9299, because a stationary tone
    carries no speaker characteristics. The test therefore contrasts a
    pure 220 Hz tone with the voice-like syllabic-harmonics signal
    (measured cosine 0.0542). Skipped with a reason when the CAM++
    model file is missing.
    """
    if not model_exists(CAMPPLUS):
        pytest.skip("CAM++ model file missing; cannot extract embeddings")
    from app.ml.audio_io import decode_audio_bytes
    from app.ml.speaker_verifier import SpeakerVerifier, get_verifier

    verifier = get_verifier()
    emb_a = verifier.extract_embedding(decode_audio_bytes(tone_wav_bytes(2.0, freq=220.0)))
    emb_b = verifier.extract_embedding(
        decode_audio_bytes(voice_like_spoof_wav_bytes(2.0))
    )
    cosine = SpeakerVerifier.cosine_similarity(emb_a, emb_b)
    assert cosine < 0.65, (
        f"expected cosine < 0.65 between a 220 Hz tone and the voice-like "
        f"signal, got {cosine}"
    )
