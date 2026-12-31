"""Map audio samples to pixels and back.

Every sample is turned into an unsigned number whose order follows the
waveform (silence = mid grey) and split into 16-bit words. The picture stacks
one plane per word and channel, most significant words first, and each plane
holds its samples in time order, left to right and top to bottom.

Everything in the WAV that is not sample data is kept in the DNG's private
data tag, so that decoding restores the original file byte for byte.
"""

import hashlib
import json
import math
import struct
from typing import Optional

import numpy as np

from . import dng, wav
from .errors import ChecksumError, Ds2pError

MAGIC = b"ds2p\0"
VERSION = 1
SILENCE = 0x8000
MIN_SIDE = 64  # raw converters tend to reject tiny pictures


def _to_words(data: bytes, kind: str, channels: int, width: int) -> np.ndarray:
    """Return uint16 words, shape (frames, channels, words), low word first."""
    samples = np.frombuffer(data, np.uint8).reshape(-1, width)
    pad = width & 1  # odd sizes get a zero byte below the least significant one
    padded = np.zeros((len(samples), width + pad), np.uint8)
    padded[:, pad:] = samples
    words = padded.view("<u2").astype(np.uint16)
    if kind == "int":
        words[:, -1] ^= SILENCE
    elif kind == "float":
        negative = words[:, -1] >= SILENCE
        words[negative] ^= 0xFFFF
        words[~negative, -1] ^= SILENCE
    return words.reshape(-1, channels, (width + pad) // 2)


def _from_words(words: np.ndarray, kind: str, width: int) -> bytes:
    words = words.reshape(-1, words.shape[-1]).copy()
    if kind == "int":
        words[:, -1] ^= SILENCE
    elif kind == "float":
        negative = words[:, -1] < SILENCE
        words[negative] ^= 0xFFFF
        words[~negative, -1] ^= SILENCE
    raw = words.astype("<u2").view(np.uint8)
    return raw[:, width & 1 :].tobytes()


def encode(wav_bytes: bytes, width: Optional[int] = None) -> bytes:
    """Convert a WAV file to a DNG file. `width` is the picture width in pixels."""
    info = wav.parse(wav_bytes)
    words = _to_words(
        wav_bytes[info.start : info.end], info.kind, info.channels, info.sample_bytes
    )
    frames, channels, depth = words.shape
    planes = channels * depth

    if width is None:
        width = max(MIN_SIDE, math.ceil(math.sqrt(1.5 * frames * planes) / 16) * 16)
    if not MIN_SIDE <= width <= dng.MAX_SIDE:
        raise Ds2pError(f"width must be between {MIN_SIDE} and {dng.MAX_SIDE}")
    rows = max(math.ceil(frames / width), math.ceil(MIN_SIDE / planes))
    if rows * planes > dng.MAX_SIDE:
        raise Ds2pError("picture would be too tall; use a larger width")

    pixels = np.zeros((planes, rows * width), np.uint16)
    pixels[:channels] = SILENCE
    # (frames, channels, low..high) -> (high..low, channels, frames)
    pixels[:, :frames] = words[:, :, ::-1].transpose(2, 1, 0).reshape(planes, frames)

    prefix, suffix = wav_bytes[: info.start], wav_bytes[info.end :]
    meta = json.dumps({
        "version": VERSION,
        "kind": info.kind,
        "sample_bytes": info.sample_bytes,
        "channels": channels,
        "rate": info.rate,
        "frames": frames,
        "prefix": len(prefix),
        "suffix": len(suffix),
        "sha256": hashlib.sha256(wav_bytes).hexdigest(),
    }).encode()
    private = MAGIC + struct.pack("<I", len(meta)) + meta + prefix + suffix
    return dng.write(pixels.reshape(planes * rows, width), private)


def decode(dng_bytes: bytes, verify: bool = True) -> bytes:
    """Restore the WAV file from a DNG made by `encode`.

    Raises ChecksumError if the result differs from the original, unless
    `verify` is false (useful for listening to a picture edited on purpose).
    """
    pixels, private = dng.read(dng_bytes)
    if not private.startswith(MAGIC):
        raise Ds2pError("this DNG contains no ds2p sound data")
    try:
        at = len(MAGIC) + 4
        size = struct.unpack_from("<I", private, len(MAGIC))[0]
        meta = json.loads(private[at : at + size])
        if meta["version"] != VERSION:
            raise Ds2pError(f"unsupported ds2p format version {meta['version']}")
        rest = private[at + size :]
        prefix = rest[: meta["prefix"]]
        suffix = rest[meta["prefix"] : meta["prefix"] + meta["suffix"]]
        frames, channels = meta["frames"], meta["channels"]
        depth = (meta["sample_bytes"] + 1) // 2
        planes = pixels.reshape(depth, channels, -1)
        if planes.shape[2] < frames:
            raise ValueError("too few pixels")
        words = planes[:, :, :frames].transpose(2, 1, 0)[:, :, ::-1]
        data = _from_words(words, meta["kind"], meta["sample_bytes"])
        checksum = meta["sha256"]
    except (struct.error, KeyError, TypeError, ValueError) as e:
        raise Ds2pError("ds2p metadata is damaged or does not match the picture") from e

    result = prefix + data + suffix
    if verify and hashlib.sha256(result).hexdigest() != checksum:
        raise ChecksumError("the picture was modified: sound differs from the original")
    return result
