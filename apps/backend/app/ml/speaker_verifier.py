"""Speaker verification with the CAM++ (3D-Speaker) embedding extractor.

R1 VALIDATION STATUS (2026-12-04, Worker D) — read before quoting any
threshold or comparing any score across runtimes:

* ``SPEAKER_THRESHOLD_VALIDATION = "NOT_VALIDATED"``: the 0.65 default
  speaker threshold has NOT been validated. Evidence on disk is one
  genuine speaker (5 enroll + 1 challenge recording): genuine
  challenge-vs-centroid cosine 0.7927, enroll-vs-centroid 0.8658–0.9342,
  min pairwise enroll cosine 0.6699. There is NO second human speaker
  in the fixtures, so FAR / FRR / EER / ROC cannot be computed and no
  threshold can be justified from data. Missing data: many genuine
  attempts from several speakers, impostor attempts from other human
  speakers, varied noise/rooms. Until that study runs, 0.65 is an
  unvalidated default, not a measured operating point.

* ``BACKEND_DEVICE_SCORE_ALIGNMENT = "NOT_VALIDATED"``: backend scores
  (this file, sherpa-onnx 2.x Python, streaming API) and on-device
  scores (SpeakerVerifier.kt, sherpa-onnx 2.0.1 Java) come from the same
  ONNX file but different runtimes, different resampling paths and
  different VAD segmentations. They MUST NOT be compared directly, and
  a backend cosine must never be judged against an on-device threshold
  (or vice versa) until a backend-vs-device alignment test runs the
  SAME audio through BOTH stacks and reports the score delta. The
  alignment test does not exist yet.
"""

import logging
import threading
from pathlib import Path

import numpy as np

from app.core.config import settings
from app.core.errors import ApiError, ModelNotAvailable

logger = logging.getLogger(__name__)

# See the module docstring: neither constant may be flipped to a
# "VALIDATED" value without the study it names.
SPEAKER_THRESHOLD_VALIDATION = "NOT_VALIDATED"
BACKEND_DEVICE_SCORE_ALIGNMENT = "NOT_VALIDATED"

_verifier: "SpeakerVerifier | None" = None
# Guards the lazy singleton (double-checked locking; see vad.py).
_verifier_load_lock = threading.Lock()


class SpeakerVerifier:
    """CAM++ speaker embedding extractor via sherpa-onnx."""

    def __init__(self, model_path: str | Path):
        import sherpa_onnx

        config = sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model=str(model_path),
            num_threads=1,
            debug=False,
            provider="cpu",
        )
        self.extractor = sherpa_onnx.SpeakerEmbeddingExtractor(config)
        self._dim = int(self.extractor.dim)
        # The extractor object is shared by every pipeline thread and
        # sherpa-onnx does not guarantee concurrent compute() calls on
        # it are safe, so embedding extraction is serialized. The
        # caller (lock_pipeline) already bounds pipeline concurrency.
        self._lock = threading.Lock()

    @property
    def dim(self) -> int:
        return self._dim

    def extract_embedding(self, samples: np.ndarray) -> np.ndarray:
        with self._lock:
            return self._extract_embedding_locked(samples)

    def _extract_embedding_locked(self, samples: np.ndarray) -> np.ndarray:
        # sherpa-onnx 2.x streaming API: compute() takes an OnlineStream,
        # not a raw ndarray (that was the 1.x API).
        stream = self.extractor.create_stream()
        stream.accept_waveform(16000, np.asarray(samples, dtype=np.float32))
        emb = np.array(
            self.extractor.compute(stream),
            dtype=np.float64,
        )
        norm = np.linalg.norm(emb)
        if norm == 0:
            raise ApiError(422, "EMPTY_EMBEDDING", "بردار صدا خالی است")
        return (emb / norm).astype(np.float32)

    @staticmethod
    def cosine_similarity(a: np.ndarray, b: np.ndarray) -> float:
        a = np.asarray(a, dtype=np.float64)
        b = np.asarray(b, dtype=np.float64)
        norm_a = np.linalg.norm(a)
        norm_b = np.linalg.norm(b)
        if norm_a == 0 or norm_b == 0:
            return 0.0
        return float(np.dot(a, b) / (norm_a * norm_b))


def get_verifier() -> SpeakerVerifier:
    """Thread-safe lazy singleton; raises ModelNotAvailable when the
    model file is absent. A second construction attempt (two threads
    racing the first load) is logged and reuses the loaded instance —
    the model is loaded once per process, never twice."""
    global _verifier
    if _verifier is None:
        with _verifier_load_lock:
            if _verifier is None:
                model_path = (
                    settings.model_dir
                    / "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
                )
                if not model_path.is_file():
                    raise ModelNotAvailable("3dspeaker CAM++")
                _verifier = SpeakerVerifier(model_path)
                logger.info("CAM++ model loaded (once per process)")
            else:
                logger.warning(
                    "CAM++ load attempted twice (concurrent first use); "
                    "reusing the already-loaded instance"
                )
    return _verifier
