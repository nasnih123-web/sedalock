"""Challenge tests: format, nonce, TTL, and single-use replay."""

import re

from tests.conftest import (
    make_user_and_device,
    silent_wav_bytes,
)


def _parse_challenge_text(text):
    """Split a challenge text into (word1, word2, number_words)."""
    from app.ml.challenge import CHALLENGE_WORDS
    from app.ml.persian_asr import persian_number_words

    tokens = text.split()
    assert len(tokens) >= 3, f"challenge text too short: {text!r}"
    word1, word2 = tokens[0], tokens[1]
    assert word1 in CHALLENGE_WORDS, f"{word1!r} not in CHALLENGE_WORDS"
    assert word2 in CHALLENGE_WORDS, f"{word2!r} not in CHALLENGE_WORDS"
    assert word1 != word2, "challenge words must be distinct"
    number_words = " ".join(tokens[2:])
    valid_numbers = {persian_number_words(n) for n in range(10, 100)}
    assert number_words in valid_numbers, (
        f"number words {number_words!r} not a valid Persian 10..99 phrase"
    )
    return word1, word2, number_words


async def test_challenge_format(client, db_session):
    _, headers, _, device = await make_user_and_device(client, db_session)
    r = await client.post(
        "/api/v1/remote-lock/challenge",
        json={"device_id": device["device_id"]},
        headers=headers,
    )
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["challenge_id"]
    assert re.fullmatch(r"[0-9a-f]{64}", data["nonce"]), (
        f"nonce must be 64 hex chars, got {data['nonce']!r}"
    )
    assert data["expires_in_seconds"] == 45
    _parse_challenge_text(data["challenge_text_fa"])


async def test_challenge_replay_after_quiet_audio(client, db_session):
    """A challenge is single-use: the first verify-and-lock (silent audio,
    422 AUDIO_TOO_QUIET) consumes it, so the second attempt is 410."""
    _, headers, _, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]
    r = await client.post(
        "/api/v1/remote-lock/challenge",
        json={"device_id": device_id},
        headers=headers,
    )
    assert r.status_code == 200, r.text
    challenge_id = r.json()["challenge_id"]

    audio = silent_wav_bytes(2.0)
    files = {"audio": ("audio.wav", audio, "audio/wav")}
    data = {"challenge_id": challenge_id, "device_id": device_id}

    first = await client.post(
        "/api/v1/remote-lock/verify-and-lock", data=data, files=files, headers=headers
    )
    assert first.status_code == 422, first.text
    assert first.json()["error_code"] == "AUDIO_TOO_QUIET"

    second = await client.post(
        "/api/v1/remote-lock/verify-and-lock", data=data, files=files, headers=headers
    )
    assert second.status_code == 410, second.text
    assert second.json()["error_code"] == "CHALLENGE_EXPIRED"
