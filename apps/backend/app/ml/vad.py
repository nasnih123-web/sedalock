"""Silero VAD (voice activity detection) via onnxruntime."""

import logging
import threading
from pathlib import Path

import numpy as np
import onnxruntime as ort

from app.core.config import settings
from app.core.errors import ModelNotAvailable

logger = logging.getLogger(__name__)

FRAME_SAMPLES = 512
FRAME_SECONDS = 0.032
SAMPLE_RATE = 16000

_vad: "SileroVad | None" = None
# Guards the lazy singleton: two concurrent first-use callers must not
# construct the ONNX session twice. Double-checked locking — the fast
# path (already loaded) takes no lock at all.
_vad_load_lock = threading.Lock()


class SileroVad:
    """Silero VAD ONNX model wrapper.

    Expected model inputs: a waveform frame of shape (1, 512) float32,
    a recurrent state of shape (2, 1, 128) float32, and a sample-rate
    tensor of shape (1,) int64. The model returns a speech probability.
    """

    def __init__(self, model_path: str | Path):
        self.session = ort.InferenceSession(
            str(model_path), providers=["CPUExecutionProvider"]
        )
        self._input_names = [inp.name for inp in self.session.get_inputs()]
        self._state: np.ndarray = np.zeros((2, 1, 128), dtype=np.float32)
        # The VAD keeps mutable recurrent state (_state): two threads
        # must never interleave frames, or each corrupts the other's
        # state. Inference is serialized through this lock; the caller
        # (lock_pipeline) already bounds how many pipelines run at once.
        self._lock = threading.Lock()
        self._reset_state()

    def _reset_state(self) -> None:
        self._state = np.zeros((2, 1, 128), dtype=np.float32)

    def is_speech(self, frame: np.ndarray) -> bool:
        frame = np.asarray(frame, dtype=np.float32).reshape(1, FRAME_SAMPLES)
        inputs = {
            self._input_names[0]: frame,
            self._input_names[1]: self._state,
            self._input_names[2]: np.array([SAMPLE_RATE], dtype=np.int64),
        }
        outputs = self.session.run(None, inputs)
        self._state = np.asarray(outputs[1], dtype=np.float32)
        prob = np.asarray(outputs[0], dtype=np.float32).reshape(-1)
        return float(prob[0]) > 0.5

    def speech_duration(self, samples: np.ndarray) -> float:
        # Serialized: _state is shared mutable state (see __init__).
        with self._lock:
            return self._speech_duration_locked(samples)

    def _speech_duration_locked(self, samples: np.ndarray) -> float:
        self._reset_state()
        samples = np.asarray(samples, dtype=np.float32)
        remainder = len(samples) % FRAME_SAMPLES
        if remainder:
            samples = np.pad(samples, (0, FRAME_SAMPLES - remainder))
        speech_frames = 0
        for start in range(0, len(samples), FRAME_SAMPLES):
            if self.is_speech(samples[start : start + FRAME_SAMPLES]):
                speech_frames += 1
        return speech_frames * FRAME_SECONDS


def get_vad() -> SileroVad:
    """Thread-safe lazy singleton; raises ModelNotAvailable when the
    model file is absent. A second construction attempt (two threads
    racing the first load) is logged and reuses the loaded instance —
    the model is loaded once per process, never twice."""
    global _vad
    if _vad is None:
        with _vad_load_lock:
            if _vad is None:
                model_path = settings.model_dir / "silero_vad.onnx"
                if not model_path.is_file():
                    raise ModelNotAvailable("silero_vad")
                _vad = SileroVad(model_path)
                logger.info("Silero VAD model loaded (once per process)")
            else:
                logger.warning(
                    "Silero VAD load attempted twice (concurrent first "
                    "use); reusing the already-loaded instance"
                )
    return _vad
