"""Persian ASR (faster-whisper) plus pure Persian text helpers.

ASR IS TRANSCRIPTION ONLY. A matching transcript proves the challenge
phrase was spoken; it proves NOTHING about WHO spoke it. Speaker
identity is established only by the CAM++ cosine gate (gate 4 in
app/services/lock_pipeline.py). No code may treat an ASR match as
speaker authentication.
"""

import logging
import re
import threading
from collections import Counter
from dataclasses import dataclass

import numpy as np

from app.core.config import settings
from app.core.errors import ModelNotAvailable

logger = logging.getLogger(__name__)

_asr: "PersianASR | None" = None
# Guards the lazy singleton (double-checked locking; see vad.py).
_asr_load_lock = threading.Lock()
# Hard bound on concurrent Whisper execution, enforced inside
# transcribe() itself so it holds for ANY caller — including a direct
# sync caller that bypasses the pipeline. Whisper large-v3-turbo is the
# heaviest model in the process (int8 CPU, ~1.6 GB weights): two of
# them running side by side would thrash CPU and memory. The pipeline
# additionally gates ASR admission with an asyncio semaphore so a
# waiting request does not hold an executor worker while it waits.
_WHIPER_CONCURRENCY = 1
_whisper_semaphore = threading.Semaphore(_WHIPER_CONCURRENCY)

_ONES = ["صفر", "یک", "دو", "سه", "چهار", "پنج", "شش", "هفت", "هشت", "نه"]
_TEENS = [
    "ده",
    "یازده",
    "دوازده",
    "سیزده",
    "چهارده",
    "پانزده",
    "شانزده",
    "هفده",
    "هجده",
    "نوزده",
]
_TENS = {
    20: "بیست",
    30: "سی",
    40: "چهل",
    50: "پنجاه",
    60: "شصت",
    70: "هفتاد",
    80: "هشتاد",
    90: "نود",
}

_PERSIAN_DIGITS = "۰۱۲۳۴۵۶۷۸۹"
_ARABIC_INDIC_DIGITS = "٠١٢٣٤٥٦٧٨٩"
# R1 (2026-12-04): Arabic-Indic digits ٠-٩ are now converted too. The
# pre-R1 regex matched only Persian ۰-۹ and ASCII digits, so an ASR
# transcript containing ٦٥ would never match "شصت و پنج".
_DIGIT_RUN_RE = re.compile(r"[۰-۹٠-٩0-9]+")
_PUNCTUATION_RE = re.compile(r"[^\w\s]", re.UNICODE)


class PersianASR:
    """faster-whisper Persian transcription."""

    def __init__(self):
        from faster_whisper import WhisperModel

        # Vendored model directory (fetch_models.sh §4). Passing a directory
        # path makes faster-whisper use it directly with NO download; passing
        # the size string ("large-v3-turbo") with download_root would make it
        # look for the HF cache layout (models--.../snapshots/<hash>/) and
        # re-download from the Hub at runtime.
        self.model = WhisperModel(
            str(settings.model_dir / "whisper-large-v3-turbo"),
            device=settings.whisper_device,
            compute_type=settings.whisper_compute_type,
        )

    def transcribe(self, samples: np.ndarray) -> str:
        # Whisper runs at most once at a time in this process (see the
        # module-level semaphore). A second caller blocks here in its
        # own worker thread; the pipeline bounds how many such callers
        # can exist, so this wait is itself bounded.
        with _whisper_semaphore:
            segments, _info = self.model.transcribe(
                np.asarray(samples, dtype=np.float32),
                language="fa",
                vad_filter=True,
                beam_size=5,
            )
            return " ".join(seg.text for seg in segments).strip()


def get_asr() -> PersianASR:
    """Thread-safe lazy singleton; any load failure becomes
    ModelNotAvailable. A second construction attempt (two threads
    racing the first load) is logged and reuses the loaded instance —
    the model is loaded once per process, never twice.

    The vendored model directory must already exist: without the
    is_dir() check, faster-whisper would treat a missing path as a
    model name and try to DOWNLOAD it from the Hub at runtime. Warm-up
    and first-use must wait for the models to be present, never force
    a download (HF Space: models arrive in the background on boot).
    """
    global _asr
    if _asr is None:
        with _asr_load_lock:
            if _asr is None:
                model_dir = settings.model_dir / "whisper-large-v3-turbo"
                if not model_dir.is_dir():
                    raise ModelNotAvailable("whisper-large-v3-turbo")
                try:
                    _asr = PersianASR()
                except Exception as exc:
                    raise ModelNotAvailable("whisper-large-v3-turbo") from exc
                logger.info("Whisper model loaded (once per process)")
            else:
                logger.warning(
                    "Whisper load attempted twice (concurrent first "
                    "use); reusing the already-loaded instance"
                )
    return _asr


def normalize_persian_text(text: str) -> str:
    """Normalize Persian text for comparison.

    Unifies Arabic letter variants, removes the zero-width non-joiner
    and punctuation (including "_"), and collapses whitespace.
    """
    text = text.replace("ي", "ی").replace("ك", "ک").replace("ة", "ه")
    text = text.replace("\u200c", "")
    text = _PUNCTUATION_RE.sub("", text)
    text = text.replace("_", "")
    return " ".join(text.split()).strip()


def persian_number_words(n: int) -> str:
    """Persian words for an integer in 0..99."""
    if 0 <= n <= 9:
        return _ONES[n]
    if 10 <= n <= 19:
        return _TEENS[n - 10]
    if n in _TENS:
        return _TENS[n]
    if 20 <= n <= 99:
        return f"{_TENS[(n // 10) * 10]} و {_ONES[n % 10]}"
    # Defensive fallback for digit runs above 99: keep the digits so the
    # caller still gets a usable token instead of an exception.
    return str(n)


def digits_to_words_in_text(text: str) -> str:
    """Replace runs of Persian, Arabic-Indic or ASCII digits with words."""

    def _replace(match: re.Match) -> str:
        run = match.group(0)
        ascii_run = run.translate(
            str.maketrans(
                _PERSIAN_DIGITS + _ARABIC_INDIC_DIGITS, "0123456789" * 2
            )
        )
        return persian_number_words(int(ascii_run))

    return _DIGIT_RUN_RE.sub(_replace, text)


def word_similarity(hypothesis: str, reference: str) -> float:
    """Counter-intersection F1 over whitespace-split normalized words."""
    hyp_tokens = normalize_persian_text(digits_to_words_in_text(hypothesis)).split()
    ref_tokens = normalize_persian_text(digits_to_words_in_text(reference)).split()
    if not hyp_tokens or not ref_tokens:
        return 0.0
    counter_hyp = Counter(hyp_tokens)
    counter_ref = Counter(ref_tokens)
    overlap = sum((counter_hyp & counter_ref).values())
    return 2 * overlap / (len(hyp_tokens) + len(ref_tokens))


# ---------------------------------------------------------------------------
# Combined phrase check (R1, Worker D).
#
# The 0.80 word-similarity gate alone is NOT a hard truth: a single F1
# number hides which words were missed and in what order, and it is
# order-blind (a shuffled reading can score the same as a correct one).
# The phrase gate therefore evaluates three signals together:
#   * similarity    -- Counter-intersection F1 (word_similarity above)
#   * word_presence -- fraction of the reference tokens (multiset) that
#                        actually occur in the hypothesis
#   * order_score   -- longest-common-subsequence length / max token count
# A phrase passes only when ALL THREE clear their floors.
#
# R1 VALIDATION STATUS: thresholds NOT_VALIDATED on broad data. The floors
# below discriminate the only two real cases on record:
#   * FAIL 2026-12-04 ~00:54: hyp "زیتونی یوز شستو پانچ" vs
#     "زیتون یوز شصت و پنج" -> sim 0.222, presence 0.20, order 0.20
#   * PASS 2026-12-04 ~01:08: hyp "شطر گل چهل و پنج" vs
#     "شتر گل چهل و پنج"     -> sim 0.800, presence 0.80, order 0.80
# The order floor (0.50) is an R1 judgment call, not a measured optimum:
# it only needs to reject grossly reordered readings while accepting the
# one-word ASR substitution above. A real threshold study needs many
# genuine readings (varied speakers, noise, accents) plus adversarial
# reordered readings; that data does not exist yet. Do NOT quote 0.80 /
# 0.80 / 0.50 as validated until that study runs.
# ---------------------------------------------------------------------------

PHRASE_MIN_SIMILARITY = 0.80
PHRASE_MIN_PRESENCE = 0.80
PHRASE_MIN_ORDER = 0.50


@dataclass
class PhraseCheck:
    """Result of the combined phrase evaluation (gate 3)."""

    similarity: float
    word_presence: float
    order_score: float
    missing_words: list[str]
    passed: bool


def _lcs_length(a: list[str], b: list[str]) -> int:
    """Longest-common-subsequence length (token order, duplicates kept)."""
    prev = [0] * (len(b) + 1)
    for x in a:
        cur = [0] * (len(b) + 1)
        for j, y in enumerate(b, start=1):
            cur[j] = prev[j - 1] + 1 if x == y else max(prev[j], cur[j - 1])
        prev = cur
    return prev[-1]


def phrase_check(hypothesis: str, reference: str) -> PhraseCheck:
    """Combined phrase evaluation: F1 + word presence + token order."""
    hyp_tokens = normalize_persian_text(digits_to_words_in_text(hypothesis)).split()
    ref_tokens = normalize_persian_text(digits_to_words_in_text(reference)).split()
    if not hyp_tokens or not ref_tokens:
        return PhraseCheck(
            similarity=0.0,
            word_presence=0.0,
            order_score=0.0,
            missing_words=list(ref_tokens),
            passed=False,
        )
    similarity = word_similarity(hypothesis, reference)
    counter_hyp = Counter(hyp_tokens)
    counter_ref = Counter(ref_tokens)
    present = sum((counter_hyp & counter_ref).values())
    word_presence = present / len(ref_tokens)
    missing = list((counter_ref - counter_hyp).elements())
    order_score = _lcs_length(hyp_tokens, ref_tokens) / max(
        len(hyp_tokens), len(ref_tokens)
    )
    passed = (
        similarity >= PHRASE_MIN_SIMILARITY
        and word_presence >= PHRASE_MIN_PRESENCE
        and order_score >= PHRASE_MIN_ORDER
    )
    return PhraseCheck(
        similarity=similarity,
        word_presence=word_presence,
        order_score=order_score,
        missing_words=missing,
        passed=passed,
    )
