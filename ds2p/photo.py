"""Turn the sensor data of any raw photo into sound (one way only)."""

import io
import struct

import numpy as np

from .errors import Ds2pError

DEFAULT_RATE = 48000
MAX_RATE = 768000


def sonify(photo: bytes, rate: int = DEFAULT_RATE) -> bytes:
    """Convert a raw photo to a mono 16-bit WAV, one sample per pixel."""
    if not 1 <= rate <= MAX_RATE:
        raise Ds2pError(f"sample rate must be between 1 and {MAX_RATE}")
    return _wav(_normalise(_sensor_pixels(photo)), rate)


def _sensor_pixels(photo: bytes) -> np.ndarray:
    import rawpy  # only needed here, and slow to load

    try:
        with rawpy.imread(io.BytesIO(photo)) as raw:
            pixels = raw.raw_image_visible
            if pixels.ndim == 3:  # already demosaiced, e.g. phone "linear" DNGs
                return pixels[..., :3].mean(axis=2, dtype=np.float32).ravel()
            return pixels.astype(np.float32).ravel()
    except (rawpy.LibRawError, rawpy.NotSupportedError) as e:
        reason = e.args[0] if e.args else e
        if isinstance(reason, bytes):
            reason = reason.decode(errors="replace")
        raise Ds2pError(f"cannot read this raw photo: {reason}") from e


def _normalise(pixels: np.ndarray) -> np.ndarray:
    """Centre on silence and scale the loudest pixel to full volume."""
    # Pixels are never negative, which would be an inaudible constant offset
    # that wastes most of the volume range.
    pixels = pixels - pixels.mean(dtype=np.float64).astype(np.float32)
    peak = np.abs(pixels).max()
    if peak > 0:
        pixels *= 32767 / peak
    return np.rint(pixels).astype("<i2")


def _wav(samples: np.ndarray, rate: int) -> bytes:
    size = samples.nbytes
    if size + 36 > 0xFFFFFFFF:
        raise Ds2pError("photo is too large for a WAV file")
    fmt = struct.pack("<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16)
    header = b"RIFF" + struct.pack("<I", size + 36) + b"WAVEfmt " + fmt
    return header + b"data" + struct.pack("<I", size) + samples.tobytes()
