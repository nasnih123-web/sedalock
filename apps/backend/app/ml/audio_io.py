"""Audio decoding helpers.

All audio processing is in RAM; raw audio is never written to disk.
"""

import io
import subprocess

import numpy as np
import soundfile as sf
from scipy.signal import resample_poly

from app.core.errors import ApiError

TARGET_SAMPLE_RATE = 16000


def decode_audio_bytes(data: bytes, filename: str | None = None) -> np.ndarray:
    """Decode audio bytes to float32 mono 16 kHz samples in [-1, 1].

    Tries soundfile first; on failure falls back to an ffmpeg subprocess
    reading from stdin and writing raw f32le PCM to stdout.
    """
    try:
        samples, samplerate = sf.read(io.BytesIO(data), always_2d=False)
    except Exception:
        samples = None
        samplerate = None
        try:
            proc = subprocess.run(
                [
                    "ffmpeg",
                    "-v",
                    "error",
                    "-i",
                    "pipe:0",
                    "-ar",
                    "16000",
                    "-ac",
                    "1",
                    "-f",
                    "f32le",
                    "pipe:1",
                ],
                input=data,
                capture_output=True,
                check=True,
            )
            out = np.frombuffer(proc.stdout, dtype=np.float32)
            return np.asarray(out, dtype=np.float32)
        except Exception as exc:
            raise ApiError(
                422, "AUDIO_DECODE_ERROR", "فایل صوتی قابل خواندن نیست"
            ) from exc
    try:
        samples = np.asarray(samples, dtype=np.float64)
        if samples.ndim == 2:
            samples = samples.mean(axis=1)
        if samplerate != TARGET_SAMPLE_RATE:
            gcd = np.gcd(int(samplerate), TARGET_SAMPLE_RATE)
            samples = resample_poly(
                samples, TARGET_SAMPLE_RATE // gcd, int(samplerate) // gcd
            )
        return np.asarray(samples, dtype=np.float32)
    except ApiError:
        raise
    except Exception as exc:
        raise ApiError(
            422, "AUDIO_DECODE_ERROR", "فایل صوتی قابل خواندن نیست"
        ) from exc


def rms_energy(samples: np.ndarray) -> float:
    """Root-mean-square energy of a sample array."""
    return float(np.sqrt(np.mean(np.asarray(samples, dtype=np.float64) ** 2)))
