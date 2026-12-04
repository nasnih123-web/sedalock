"""Pure unit tests: Persian helpers, challenge format, signing, cosine.

No models, no network, no database.
"""

import base64

import numpy as np
import pytest

from app.core.security import (
    canonical_string,
    get_server_public_key_b64,
    sign_canonical_fields,
    verify_canonical_signature,
)
from app.ml.challenge import CHALLENGE_WORDS, generate_challenge_text
from app.ml.persian_asr import (
    digits_to_words_in_text,
    normalize_persian_text,
    persian_number_words,
    word_similarity,
)
from app.ml.speaker_verifier import SpeakerVerifier


def test_normalize_arabic_letters_and_zwnj():
    # Arabic ي/ك -> Persian ی/ک, ة -> ه; ZWNJ removed; whitespace collapsed.
    assert normalize_persian_text("كتاب ي") == "کتاب ی"
    assert normalize_persian_text("می‌شود") == "میشود"
    assert normalize_persian_text("  سلام   دنیا  ") == "سلام دنیا"
    assert normalize_persian_text("خانهٔ من") == "خانه من"


def test_digits_to_words_in_text():
    assert digits_to_words_in_text("۷۴") == "هفتاد و چهار"
    assert digits_to_words_in_text("74") == "هفتاد و چهار"
    assert digits_to_words_in_text("عدد ۱۰ است") == "عدد ده است"


def test_persian_number_words():
    assert persian_number_words(74) == "هفتاد و چهار"
    assert persian_number_words(10) == "ده"
    assert persian_number_words(99) == "نود و نه"
    assert persian_number_words(0) == "صفر"
    assert persian_number_words(20) == "بیست"
    assert persian_number_words(11) == "یازده"


def test_word_similarity():
    assert word_similarity("سپر آبی هفتاد و چهار", "سپر آبی هفتاد و چهار") == 1.0
    assert word_similarity("سپر آبی هفتاد و چهار", "سپر قرمز هفتاد و چهار") < 1.0
    assert word_similarity("سپر آبی هفتاد و چهار", "سپر قرمز هفتاد و چهار") > 0.0
    assert word_similarity("", "سپر") == 0.0


def test_canonical_sign_verify_roundtrip():
    fields = {
        "action": "LOCK_DEVICE_NOW",
        "command_id": "abc123",
        "device_id": "dev-1",
        "issued_at_ms": "1700000000000",
        "expires_at_ms": "1700000090000",
        "nonce": "00" * 32,
        "lock_mode": "device_admin",
    }
    # Canonical form: sorted "k=v" lines joined by "\n".
    assert canonical_string(fields) == (
        "action=LOCK_DEVICE_NOW\n"
        "command_id=abc123\n"
        "device_id=dev-1\n"
        "expires_at_ms=1700000090000\n"
        "issued_at_ms=1700000000000\n"
        "lock_mode=device_admin\n"
        "nonce=" + "00" * 32
    )
    signature = sign_canonical_fields(fields)
    pub = get_server_public_key_b64()
    assert verify_canonical_signature(fields, signature, pub) is True

    tampered = dict(fields, lock_mode="accessibility")
    assert verify_canonical_signature(tampered, signature, pub) is False

    wrong_sig = base64.b64encode(b"\x00" * 64).decode("ascii")
    assert verify_canonical_signature(fields, wrong_sig, pub) is False


def test_challenge_word_list():
    assert len(CHALLENGE_WORDS) == 200
    assert len(set(CHALLENGE_WORDS)) == 200, "CHALLENGE_WORDS must be unique"


def test_challenge_text_format():
    for _ in range(20):
        text = generate_challenge_text()
        tokens = text.split()
        assert tokens[0] in CHALLENGE_WORDS
        assert tokens[1] in CHALLENGE_WORDS
        assert tokens[0] != tokens[1]
        number_words = " ".join(tokens[2:])
        assert number_words in {persian_number_words(n) for n in range(10, 100)}


def test_cosine_similarity():
    a = np.array([1.0, 0.0, 0.0])
    assert SpeakerVerifier.cosine_similarity(a, a) == pytest.approx(1.0)
    b = np.array([0.0, 1.0, 0.0])
    assert SpeakerVerifier.cosine_similarity(a, b) == pytest.approx(0.0)
    assert SpeakerVerifier.cosine_similarity(a, -a) == pytest.approx(-1.0)
    assert SpeakerVerifier.cosine_similarity(np.zeros(3), a) == 0.0
