"""Turn the sensor data of any raw photo into sound, and get the photo back.

The sound alone cannot restore the photo file: its compression, colour data and
metadata are not in the samples. The original file therefore travels in an extra
chunk of the WAV, which audio players skip.
"""

import hashlib
import io
import struct
from typing import Optional

import numpy as np

from . import wav
from .errors import ChecksumError, Ds2pError

DEFAULT_RATE = 48000
MAX_RATE = 768000
PHOTO_CHUNK = b"ds2p"  # SHA-256 of the photo file, then the file itself


def sonify(photo: bytes, rate: int = DEFAULT_RATE, keep_photo: bool = True) -> bytes:
    """Convert a raw photo to a mono 16-bit WAV, one sample per pixel.

    The WAV also carries the photo itself for `restore_photo`, unless
    `keep_photo` is false.
    """
    if not 1 <= rate <= MAX_RATE:
        raise Ds2pError(f"sample rate must be between 1 and {MAX_RATE}")
    samples = _normalise(_sensor_pixels(photo))
    return _wav(samples, rate, photo if keep_photo else None)


def restore_photo(wav_bytes: bytes, verify: bool = True) -> bytes:
    """Return the original photo file from a WAV made by `sonify`."""
    for chunk, start, end in wav.chunks(wav_bytes):
        if chunk == PHOTO_CHUNK:
            checksum, photo = wav_bytes[start : start + 32], wav_bytes[start + 32 : end]
            if verify and hashlib.sha256(photo).digest() != checksum:
                raise ChecksumError("the photo stored in this WAV is damaged")
            return photo
    raise Ds2pError("this WAV contains no photo to restore")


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


def _wav(samples: np.ndarray, rate: int, photo: Optional[bytes]) -> bytes:
    fmt = struct.pack("<HHIIHH", 1, 1, rate, rate * 2, 2, 16)
    parts = [(b"fmt ", [fmt]), (b"data", [samples.tobytes()])]
    if photo is not None:
        parts.append((PHOTO_CHUNK, [hashlib.sha256(photo).digest(), photo]))

    body = [b"WAVE"]
    for name, content in parts:
        size = sum(map(len, content))
        body += [name, struct.pack("<I", size & 0xFFFFFFFF), *content, b"\0" * (size & 1)]
    total = sum(map(len, body))
    if total > 0xFFFFFFFF:
        raise Ds2pError("photo is too large for a WAV file")
    return b"".join([b"RIFF", struct.pack("<I", total), *body])
