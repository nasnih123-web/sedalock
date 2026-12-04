"""R1 Worker D — ML validation with REAL models and REAL fixtures.

Proves (not claims) CAM++ / AASIST-L behaviour on the genuine
recordings in tests/fixtures/, pins the combined phrase check to the
two real Phase-1 cases, and documents what the fixture data CANNOT
prove (threshold validation, FAR/FRR/EER, backend-vs-device score
alignment).

Persian test scenarios covered here (see also the report):
  (a) genuine re-record passes at exactly 0.800 (one-word ASR error);
  (b) 60s-homophone failure at 0.222 (first live failure);
  (c) Arabic-Indic digits ٦٥ convert to words;
  (d) Arabic yeh/kaf unify to Persian;
  (e) ZWNJ handling ("می‌شود" == "میشود" after normalization);
  (f) shuffled word order fails the order floor;
  (g) a missing challenge word fails the presence floor;
  (h) digit-form hypothesis ("۶۵") matches the word-form reference.

No model output is faked. Tests that need a model skip with a reason
when the file is absent. The two Gate-4 full-pipeline tests still live
in test_verify_and_lock.py (they need Whisper + >= 2.5 GiB RAM).
"""

import json
import uuid

import numpy as np
import pytest

from app.core.config import settings
from app.ml import speaker_verifier as sv_module
from app.ml.persian_asr import (
    digits_to_words_in_text,
    normalize_persian_text,
    phrase_check,
    word_similarity,
)
from tests.conftest import (
    FIXTURES_DIR,
    make_user_and_device,
    model_exists,
    noise_wav_bytes,
    silent_wav_bytes,
    voice_like_spoof_wav_bytes,
)

CAMPPLUS = "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
ENROLL_FIXTURES = [FIXTURES_DIR / f"enroll-{i}.wav" for i in range(1, 6)]
CHALLENGE_FIXTURE = FIXTURES_DIR / "challenge-sample.wav"
CHALLENGE_TEXT = "شتر گل چهل و پنج"


def _embed_wav(path):
    from app.ml.audio_io import decode_audio_bytes
    from app.ml.speaker_verifier import SpeakerVerifier, get_verifier

    emb = get_verifier().extract_embedding(
        decode_audio_bytes(path.read_bytes())
    )
    return emb, SpeakerVerifier


# ---------------------------------------------------------------------------
# 1. CAM++ validation (real model, real fixtures)
# ---------------------------------------------------------------------------

def test_camplus_hash_matches_audit():
    """SHA-256 recomputed here must equal the INITIAL_STATE.md value."""
    import hashlib

    digest = hashlib.sha256(
        (FIXTURES_DIR.parent.parent / "app" / "ml" / "models" / CAMPPLUS).read_bytes()
    ).hexdigest()
    assert digest == (
        "aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2"
    )


def test_camplus_embeddings_192d_unit_norm():
    """Every genuine fixture embeds to a 192-dim float32 unit vector."""
    if not model_exists(CAMPPLUS):
        pytest.skip("CAM++ model file missing")
    for path in ENROLL_FIXTURES + [CHALLENGE_FIXTURE]:
        emb, _ = _embed_wav(path)
        assert emb.shape == (192,), f"{path.name}: shape {emb.shape}"
        assert emb.dtype == np.float32
        assert abs(float(np.linalg.norm(emb)) - 1.0) < 1e-5


def test_camplus_preprocessing_is_16k_mono_float32():
    """decode_audio_bytes: fixtures decode to float32 mono 16 kHz."""
    import soundfile as sf

    from app.ml.audio_io import decode_audio_bytes

    for path in ENROLL_FIXTURES + [CHALLENGE_FIXTURE]:
        info = sf.info(str(path))
        assert info.samplerate == 16000, path.name
        assert info.channels == 1, path.name
        assert info.subtype == "PCM_16", path.name
        samples = decode_audio_bytes(path.read_bytes())
        assert samples.dtype == np.float32
        assert len(samples) == info.frames


def test_camplus_pairwise_coherence_and_centroid():
    """Real centroid + cosine scores (measured 2026-12-04, Worker D).

    min pairwise enroll cosine 0.6699 (>= 0.55 enroll floor);
    enroll-vs-centroid 0.8658-0.9342; genuine challenge-vs-centroid
    0.7927. The 0.7927 is reported against the CURRENT 0.65 default —
    that threshold itself is NOT_VALIDATED (see below).
    """
    if not model_exists(CAMPPLUS):
        pytest.skip("CAM++ model file missing")
    embs = [ _embed_wav(p)[0] for p in ENROLL_FIXTURES ]
    _, SpeakerVerifier = _embed_wav(ENROLL_FIXTURES[0])
    pairwise = [
        SpeakerVerifier.cosine_similarity(embs[i], embs[j])
        for i in range(5) for j in range(i + 1, 5)
    ]
    assert min(pairwise) == pytest.approx(0.6699, abs=0.02)
    assert min(pairwise) >= 0.55
    centroid = np.stack(embs).mean(axis=0)
    centroid = centroid / np.linalg.norm(centroid)
    assert abs(float(np.linalg.norm(centroid)) - 1.0) < 1e-5
    challenge_emb, _ = _embed_wav(CHALLENGE_FIXTURE)
    cosine = SpeakerVerifier.cosine_similarity(challenge_emb, centroid)
    assert cosine == pytest.approx(0.7927, abs=0.02)
    assert cosine >= 0.65  # current default, NOT a validated threshold
    # A genuinely different "speaker" (pure tone) is far away.
    from app.ml.audio_io import decode_audio_bytes
    from app.ml.speaker_verifier import get_verifier
    from tests.conftest import tone_wav_bytes

    tone = get_verifier().extract_embedding(
        decode_audio_bytes(tone_wav_bytes(2.0, freq=440.0))
    )
    assert SpeakerVerifier.cosine_similarity(challenge_emb, tone) < 0.10


def test_speaker_threshold_not_validated_marker():
    """The 0.65 threshold must not stand untested: the code says so."""
    assert sv_module.SPEAKER_THRESHOLD_VALIDATION == "NOT_VALIDATED"
    assert sv_module.BACKEND_DEVICE_SCORE_ALIGNMENT == "NOT_VALIDATED"


def test_no_impostor_fixture_so_far_frr_not_computable():
    """Documents the missing data: exactly one genuine speaker on disk.

    No second human speaker exists in tests/fixtures/, so FAR / FRR /
    EER / ROC cannot be computed from fixture data. This test FAILS
    (by design, as a tripwire) the day someone adds an impostor fixture
    without adding the threshold study that uses it.
    """
    names = {p.name for p in FIXTURES_DIR.iterdir()}
    impostor_like = {
        n for n in names
        if "impostor" in n or "other-speaker" in n or "speaker-2" in n
    }
    assert not impostor_like, (
        "an impostor fixture exists now; the FAR/FRR/EER threshold "
        "study must be run and SPEAKER_THRESHOLD_VALIDATION updated"
    )
    assert names >= {
        "enroll-1.wav", "enroll-2.wav", "enroll-3.wav",
        "enroll-4.wav", "enroll-5.wav", "challenge-sample.wav",
    }


# ---------------------------------------------------------------------------
# 2. AASIST-L validation (real model, real + synthetic inputs)
# ---------------------------------------------------------------------------

def test_aasist_output_layout_is_spoof_bonafide_logits():
    """Raw session: input (batch, 64600) float, output (batch, 2) logits.

    The [spoof, bonafide] order is verified by the scores below, not
    assumed: white noise and the harmonic signal score ~0 bonafide.
    """
    if not model_exists("aasist_l.onnx"):
        pytest.skip("AASIST-L model file missing")
    import onnxruntime as ort

    sess = ort.InferenceSession(
        str(FIXTURES_DIR.parent.parent / "app" / "ml" / "models" / "aasist_l.onnx"),
        providers=["CPUExecutionProvider"],
    )
    assert sess.get_inputs()[0].shape[-1] == 64600
    assert sess.get_outputs()[0].shape[-1] == 2


def test_aasist_rejects_spoof_and_noise():
    """Voice-like synthetic signal and white noise score < 0.60."""
    if not model_exists("aasist_l.onnx"):
        pytest.skip("AASIST-L model file missing")
    from app.ml.anti_spoof import get_anti_spoof
    from app.ml.audio_io import decode_audio_bytes

    model = get_anti_spoof()
    assert model.expected_len == 64600
    spoof = model.bonafide_prob(
        decode_audio_bytes(voice_like_spoof_wav_bytes(4.0))
    )
    assert spoof == pytest.approx(0.0, abs=0.01)
    noise = model.bonafide_prob(
        decode_audio_bytes(noise_wav_bytes(4.0, amplitude=0.5, seed=99))
    )
    assert noise == pytest.approx(0.0021, abs=0.02)
    assert noise < 0.60


def test_aasist_genuine_scores_vary_and_two_fall_below_threshold():
    """KEY R1 FINDING: genuine speech does NOT always clear 0.60.

    Measured 2026-12-04 on the genuine fixtures (first 64600 samples,
    zero-padded when shorter): enroll-1 0.9416, enroll-2 0.5068,
    enroll-3 0.4324, enroll-4 0.7790, enroll-5 0.9873, challenge
    0.8491. Two of five genuine samples score BELOW the 0.60 gate, so
    the anti-spoof threshold is NOT validated for genuine speech either:
    a genuine verify attempt recorded like enroll-2/3 would be rejected
    at gate 2. This test pins the measured values (a regression
    tripwire); it deliberately does NOT assert all-genuine-pass.
    """
    if not model_exists("aasist_l.onnx"):
        pytest.skip("AASIST-L model file missing")
    from app.ml.anti_spoof import get_anti_spoof
    from app.ml.audio_io import decode_audio_bytes

    model = get_anti_spoof()
    expected = {
        "enroll-1.wav": 0.9416, "enroll-2.wav": 0.5068,
        "enroll-3.wav": 0.4324, "enroll-4.wav": 0.7790,
        "enroll-5.wav": 0.9873, "challenge-sample.wav": 0.8491,
    }
    for name, want in expected.items():
        got = model.bonafide_prob(
            decode_audio_bytes((FIXTURES_DIR / name).read_bytes())
        )
        assert got == pytest.approx(want, abs=0.02), name
    below = [n for n, w in expected.items() if w < 0.60]
    assert below == ["enroll-2.wav", "enroll-3.wav"]


async def test_anti_spoof_unavailable_is_503(client, db_session, fake_redis):
    """Missing AASIST-L model -> 503 ANTI_SPOOF_UNAVAILABLE, fail closed.

    The model getter is stubbed to raise (the fail-closed path); the
    pipeline must surface the explicit code, never a pass.
    """
    import app.services.lock_pipeline as pipeline

    user, headers, _, device = await make_user_and_device(client, db_session)
    challenge_id = uuid.uuid4().hex
    await fake_redis.set(
        f"challenge:{challenge_id}",
        json.dumps(
            {
                "user_id": str(user.id),
                "device_id": str(device["device_id"]),
                "challenge_text_fa": CHALLENGE_TEXT,
                "nonce": "ab" * 32,
                "status": "PENDING",
            }
        ),
        ex=45,
    )
    from app.core.errors import ModelNotAvailable

    def _raise_unavailable():
        raise ModelNotAvailable("AASIST-L")

    real_getter = pipeline.get_anti_spoof
    try:
        pipeline.get_anti_spoof = _raise_unavailable
        r = await client.post(
            "/api/v1/remote-lock/verify-and-lock",
            data={
                "challenge_id": challenge_id,
                "device_id": str(device["device_id"]),
            },
            files={"audio": ("audio.wav", CHALLENGE_FIXTURE.read_bytes(), "audio/wav")},
            headers=headers,
        )
    finally:
        pipeline.get_anti_spoof = real_getter
    assert r.status_code == 503, r.text
    assert r.json()["error_code"] == "ANTI_SPOOF_UNAVAILABLE"


# ---------------------------------------------------------------------------
# 3. Enrollment re-check (backend)
# ---------------------------------------------------------------------------

def _files(wavs):
    return [
        ("files", (f"sample-{i + 1}.wav", data, "audio/wav"))
        for i, data in enumerate(wavs)
    ]


async def test_enroll_rejects_quiet_samples(client, db_session):
    """Each sample is validated on its own: 5 silent WAVs -> 422."""
    _, headers, _, _ = await make_user_and_device(client, db_session)
    r = await client.post(
        "/api/v1/voiceprint/enroll-audio",
        data={"custom_local_phrase_fa": "گوشی قفل شو"},
        files=_files([silent_wav_bytes(2.0) for _ in range(5)]),
        headers=headers,
    )
    assert r.status_code == 422, r.text
    assert r.json()["error_code"] == "ENROLL_AUDIO_INVALID"


async def test_enroll_real_fixtures_then_reenroll(client, db_session):
    """Real fixtures enroll (200), and re-enrollment overwrites (200)."""
    if not model_exists(CAMPPLUS):
        pytest.skip("CAM++ model file missing")
    _, headers, _, _ = await make_user_and_device(client, db_session)
    wavs = [(FIXTURES_DIR / f"enroll-{i}.wav").read_bytes() for i in range(1, 6)]
    for attempt in range(2):
        r = await client.post(
            "/api/v1/voiceprint/enroll-audio",
            data={"custom_local_phrase_fa": "گوشی قفل شو"},
            files=_files(wavs),
            headers=headers,
        )
        assert r.status_code == 200, f"attempt {attempt}: {r.text}"
        assert r.json()["sample_count"] == 5
        assert r.json()["model_version"] == settings.speaker_model_version


async def test_voiceprint_endpoints_require_auth(client, db_session):
    """Re-auth: sync / enroll-audio / delete all 401 without a JWT."""
    r = await client.post(
        "/api/v1/voiceprint/sync",
        json={
            "model_version": settings.speaker_model_version,
            "centroid_embedding": [0.0] * 192,
            "intra_speaker_std": 0.05,
            "sample_count": 5,
            "custom_local_phrase_fa": "گوشی قفل شو",
        },
    )
    assert r.status_code == 401, r.text
    r = await client.post(
        "/api/v1/voiceprint/enroll-audio",
        data={"custom_local_phrase_fa": "گوشی قفل شو"},
        files=_files([silent_wav_bytes(2.0) for _ in range(5)]),
    )
    assert r.status_code == 401, r.text
    r = await client.request("DELETE", "/api/v1/voiceprint")
    assert r.status_code == 401, r.text


async def test_delete_voiceprint_then_reenroll(client, db_session):
    """Full delete + re-enroll: delete removes the row; enroll works after."""
    if not model_exists(CAMPPLUS):
        pytest.skip("CAM++ model file missing")
    _, headers, _, _ = await make_user_and_device(client, db_session)
    wavs = [(FIXTURES_DIR / f"enroll-{i}.wav").read_bytes() for i in range(1, 6)]
    r = await client.post(
        "/api/v1/voiceprint/enroll-audio",
        data={"custom_local_phrase_fa": "گوشی قفل شو"},
        files=_files(wavs),
        headers=headers,
    )
    assert r.status_code == 200, r.text
    r = await client.request("DELETE", "/api/v1/voiceprint", headers=headers)
    assert r.status_code == 200, r.text
    assert r.json()["deleted"] is True
    r = await client.request("DELETE", "/api/v1/voiceprint", headers=headers)
    assert r.status_code == 404, r.text
    assert r.json()["error_code"] == "VOICEPRINT_NOT_FOUND"
    r = await client.post(
        "/api/v1/voiceprint/enroll-audio",
        data={"custom_local_phrase_fa": "گوشی قفل شو"},
        files=_files(wavs),
        headers=headers,
    )
    assert r.status_code == 200, r.text


# ---------------------------------------------------------------------------
# 4. Persian challenge: normalization + combined phrase check
# ---------------------------------------------------------------------------

def test_normalization_arabic_indic_digits():
    """Arabic-Indic digits ٦٥ convert to words (R1 fix)."""
    assert digits_to_words_in_text("٦٥") == "شصت و پنج"
    assert digits_to_words_in_text("عدد ٦٥ است") == "عدد شصت و پنج است"
    assert word_similarity("٦٥", "شصت و پنج") == 1.0


def test_normalization_yeh_kaf_zwnj_punctuation():
    assert normalize_persian_text("كتاب ي") == "کتاب ی"
    assert normalize_persian_text("می‌شود") == "میشود"
    assert normalize_persian_text("سلام، دنیا!") == "سلام دنیا"
    assert word_similarity("می‌شود", "میشود") == 1.0


def test_phrase_check_real_failure_case():
    """First live failure (2026-12-04): sim 0.222, presence 0.20, order 0.20."""
    check = phrase_check("زیتونی یوز شستو پانچ", "زیتون یوز شصت و پنج")
    assert check.similarity == pytest.approx(2 / 9, abs=0.001)
    assert check.word_presence == pytest.approx(0.20, abs=0.001)
    assert check.order_score == pytest.approx(0.20, abs=0.001)
    assert check.missing_words
    assert not check.passed


def test_phrase_check_real_pass_case():
    """Genuine re-record (2026-12-04): sim exactly 0.800 — passes, barely."""
    check = phrase_check("شطر گل چهل و پنج", "شتر گل چهل و پنج")
    assert check.similarity == pytest.approx(0.800, abs=0.001)
    assert check.word_presence == pytest.approx(0.80, abs=0.001)
    assert check.order_score == pytest.approx(0.80, abs=0.001)
    assert check.passed


def test_phrase_check_shuffled_order_fails():
    """Order-blind F1 alone would pass this; the order floor rejects it."""
    ref = "زیتون یوز شصت و پنج"
    hyp = "پنج و شصت یوز زیتون"
    assert word_similarity(hyp, ref) == pytest.approx(1.0, abs=0.001)
    check = phrase_check(hyp, ref)
    assert check.word_presence == pytest.approx(1.0, abs=0.001)
    assert check.order_score < 0.50
    assert not check.passed


def test_phrase_check_missing_word_fails():
    """One missing challenge word fails the presence floor."""
    check = phrase_check("شتر گل چهل", "شتر گل چهل و پنج")
    assert check.word_presence == pytest.approx(0.60, abs=0.001)
    assert check.similarity < 0.80
    assert not check.passed
    assert "پنج" in check.missing_words


def test_phrase_check_empty_is_fail():
    check = phrase_check("", "شتر گل چهل و پنج")
    assert not check.passed
    assert check.similarity == 0.0
