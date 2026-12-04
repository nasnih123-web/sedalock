"""Enroll-audio tests: validation paths + happy path with the real CAM++ model.

The happy path first tries to download one CC-0 Persian clip from Mozilla
Common Voice (datasets-server rows API); if that fails it synthesizes
5 sine tones with slight variation. If the model is present but the tones
fail the >= 0.55 pairwise-coherence check, the actual minimum pairwise
cosine is reported in the failure message (the threshold is never weakened
and the model is never faked).
"""

import io
import subprocess
import wave

import pytest

from tests.conftest import (
    make_user_and_device,
    model_exists,
    tone_wav_bytes,
)

CAMPPLUS = "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
ENROLL_URL = "/api/v1/voiceprint/enroll-audio"


def _files(wavs):
    return [
        ("files", (f"sample-{i + 1}.wav", data, "audio/wav"))
        for i, data in enumerate(wavs)
    ]


async def _enroll(client, headers, wavs, phrase="گوشی قفل شو"):
    return await client.post(
        ENROLL_URL,
        data={"custom_local_phrase_fa": phrase},
        files=_files(wavs),
        headers=headers,
    )


async def test_enroll_wrong_file_count_422(client, db_session):
    _, headers, _, _ = await make_user_and_device(client, db_session)
    r = await _enroll(client, headers, [tone_wav_bytes(2.0) for _ in range(4)])
    assert r.status_code == 422, r.text


async def test_enroll_wrong_sample_rate_422(client, db_session):
    _, headers, _, _ = await make_user_and_device(client, db_session)
    wavs = [tone_wav_bytes(2.0, sr=8000) for _ in range(5)]
    r = await _enroll(client, headers, wavs)
    assert r.status_code == 422, r.text


async def test_enroll_duration_out_of_range_422(client, db_session):
    _, headers, _, _ = await make_user_and_device(client, db_session)
    too_short = [tone_wav_bytes(1.0) for _ in range(5)]
    r = await _enroll(client, headers, too_short)
    assert r.status_code == 422, r.text
    too_long = [tone_wav_bytes(7.0) for _ in range(5)]
    r = await _enroll(client, headers, too_long)
    assert r.status_code == 422, r.text


def _try_common_voice_clip():
    """Download one CC-0 Persian clip from Mozilla Common Voice.

    Uses the HuggingFace datasets-server rows API to get a validated
    Persian clip URL, downloads the mp3 and converts it to 16 kHz mono
    WAV with ffmpeg. Returns WAV bytes, or None on any failure.
    """
    import httpx

    try:
        rows_url = (
            "https://huggingface.co/api/datasets/mozilla-foundation/common_voice_16_1/rows"
            "?dataset=mozilla-foundation%2Fcommon_voice_16_1"
            "&config=fa&split=validated&offset=0&length=1"
        )
        with httpx.Client(timeout=15.0, follow_redirects=True) as http:
            resp = http.get(rows_url)
            resp.raise_for_status()
            rows = resp.json().get("rows", [])
            if not rows:
                return None
            audio = rows[0]["row"].get("audio") or {}
            src = audio.get("src")
            if not src:
                return None
            clip = http.get(src, timeout=20.0)
            clip.raise_for_status()
            mp3 = clip.content
        proc = subprocess.run(
            ["ffmpeg", "-v", "error", "-i", "pipe:0", "-ar", "16000",
             "-ac", "1", "-f", "wav", "pipe:1"],
            input=mp3, capture_output=True, timeout=30,
        )
        if proc.returncode != 0 or not proc.stdout:
            return None
        with wave.open(io.BytesIO(proc.stdout), "rb") as w:
            duration = w.getnframes() / w.getframerate()
        if duration < 1.5:
            return None
        if duration > 6.0:
            proc = subprocess.run(
                ["ffmpeg", "-v", "error", "-i", "pipe:0", "-ar", "16000",
                 "-ac", "1", "-t", "5.0", "-f", "wav", "pipe:1"],
                input=mp3, capture_output=True, timeout=30,
            )
            if proc.returncode != 0 or not proc.stdout:
                return None
        return proc.stdout
    except Exception:
        return None


def _min_pairwise_cosine(wavs):
    """Minimum pairwise cosine between the real CAM++ embeddings of wavs."""
    from app.ml.audio_io import decode_audio_bytes
    from app.ml.speaker_verifier import SpeakerVerifier, get_verifier

    verifier = get_verifier()
    embs = [verifier.extract_embedding(decode_audio_bytes(w)) for w in wavs]
    worst = 1.0
    for i in range(len(embs)):
        for j in range(i + 1, len(embs)):
            worst = min(worst, SpeakerVerifier.cosine_similarity(embs[i], embs[j]))
    return worst


async def test_enroll_happy_path(client, db_session):
    if not model_exists(CAMPPLUS):
        pytest.skip("CAM++ model file missing; enrollment cannot run")
    _, headers, _, _ = await make_user_and_device(client, db_session)

    clip = _try_common_voice_clip()
    if clip is not None:
        wavs = [clip] * 5
        source = "Mozilla Common Voice Persian clip (same clip x5)"
    else:
        freqs = [440.0, 445.0, 450.0, 435.0, 442.0]
        wavs = [tone_wav_bytes(2.0, freq=f) for f in freqs]
        source = "synthesized sine tones (440-450 Hz)"

    r = await _enroll(client, headers, wavs)
    if r.status_code != 200:
        worst = _min_pairwise_cosine(wavs)
        pytest.fail(
            f"enroll-audio failed with {r.status_code} {r.text} "
            f"(source: {source}; coherence threshold is 0.55; "
            f"actual min pairwise cosine of the 5 samples: {worst:.4f})"
        )
    data = r.json()
    assert data["sample_count"] == 5
    assert data["model_version"]
    assert "intra_speaker_std" in data
    assert "centroid_norm" in data
    # R1: the enroll response must disclose the audio handling -- raw
    # audio is sent to the server, processed in memory only, never stored.
    assert data["audio_storage"] == "memory_only"
    assert data["privacy_notice"]
    assert "RAM" in data["privacy_notice"] or "حافظه" in data["privacy_notice"]
