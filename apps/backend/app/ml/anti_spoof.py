"""Anti-spoofing with AASIST-L via onnxruntime.

Fail closed: callers must let ModelNotAvailable propagate when the model
file is absent (see settings.anti_spoof_fail_closed); this module never
silently disables the check. The lock pipeline maps a missing model to
the explicit 503 ANTI_SPOOF_UNAVAILABLE error (lock_pipeline.py gate 2).

SCOPE — what this model is and is not: AASIST-L scores whether the audio
looks like a live human voice versus a replayed/synthesized artefact
under THIS model, on THIS input window. It is NOT a claim of full
deepfake resistance: no such claim is made anywhere in this codebase,
and none may be added without a spoof corpus evaluation. The output is
a calibrated probability ONLY in the sense documented below: raw logits
are converted with softmax over the [spoof, bonafide] layout (or a
sigmoid for the single-logit layout). The [spoof, bonafide] order was
verified against the real model (2026-12-03): white noise scores
bonafide 0.0047, a harmonic synthetic signal 0.0000.
"""

import logging
import threading
from pathlib import Path

import numpy as np
import onnxruntime as ort

from app.core.config import settings
from app.core.errors import ModelNotAvailable

logger = logging.getLogger(__name__)

DEFAULT_EXPECTED_LEN = 64600

_anti_spoof: "AntiSpoof | None" = None
# Guards the lazy singleton (double-checked locking; see vad.py).
_anti_spoof_load_lock = threading.Lock()


class AntiSpoof:
    """AASIST-L ONNX model wrapper.

    Assumptions about the model (documented here because they depend on
    the exact exported graph):
    - Single input: raw waveform, shape (1, N) float32. The expected
      length N is read from the input shape when it is a fixed integer,
      otherwise DEFAULT_EXPECTED_LEN (64600 samples, ~4.04 s at 16 kHz).
    - Single output: logits. Two layouts are supported:
      * shape (2,) [spoof, bonafide] -- index 1 is the bonafide class,
        so the bonafide probability is softmax(logits)[1];
      * shape (1,) -- a single bonafide logit, passed through a sigmoid.
    """

    def __init__(self, model_path: str | Path):
        self.session = ort.InferenceSession(
            str(model_path), providers=["CPUExecutionProvider"]
        )
        self.input_name = self.session.get_inputs()[0].name
        self.expected_len = DEFAULT_EXPECTED_LEN
        shape = self.session.get_inputs()[0].shape
        if shape:
            last_dim = shape[-1]
            if isinstance(last_dim, int) and last_dim > 0:
                self.expected_len = int(last_dim)
        # onnxruntime documents Session.run as thread-safe, but the
        # session is shared by every pipeline thread, so inference is
        # serialized anyway: one lock, zero doubt, negligible cost
        # (a single AASIST-L run is milliseconds).
        self._lock = threading.Lock()

    def bonafide_prob(self, samples: np.ndarray) -> float:
        with self._lock:
            return self._bonafide_prob_locked(samples)

    def _bonafide_prob_locked(self, samples: np.ndarray) -> float:
        x = np.asarray(samples, dtype=np.float32)
        if len(x) < self.expected_len:
            x = np.pad(x, (0, self.expected_len - len(x)))
        elif len(x) > self.expected_len:
            x = x[: self.expected_len]
        outputs = self.session.run(None, {self.input_name: x.reshape(1, -1)})
        logits = np.asarray(outputs[0], dtype=np.float64)
        if logits.ndim == 2 and logits.shape[0] == 1:
            logits = logits[0]
        if logits.shape == (2,):
            shifted = logits - np.max(logits)
            exp = np.exp(shifted)
            probs = exp / np.sum(exp)
            # Index 1 is the bonafide class: output layout is
            # (1, 2) / (2,) == [spoof, bonafide].
            return float(probs[1])
        if logits.shape == (1,):
            return float(1.0 / (1.0 + np.exp(-logits[0])))
        raise ValueError(f"Unexpected AASIST-L output shape: {logits.shape}")


def get_anti_spoof() -> AntiSpoof:
    """Thread-safe lazy singleton; raises ModelNotAvailable when the
    model file is absent. A second construction attempt (two threads
    racing the first load) is logged and reuses the loaded instance —
    the model is loaded once per process, never twice."""
    global _anti_spoof
    if _anti_spoof is None:
        with _anti_spoof_load_lock:
            if _anti_spoof is None:
                model_path = settings.model_dir / "aasist_l.onnx"
                if not model_path.is_file():
                    raise ModelNotAvailable("AASIST-L")
                _anti_spoof = AntiSpoof(model_path)
                logger.info("AASIST-L model loaded (once per process)")
            else:
                logger.warning(
                    "AASIST-L load attempted twice (concurrent first "
                    "use); reusing the already-loaded instance"
                )
    return _anti_spoof
