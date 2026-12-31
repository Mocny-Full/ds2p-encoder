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

from . import dng, sounds, wav
from .errors import ChecksumError, Ds2pError, NoSoundError

MAGIC = b"ds2p\0"
VERSION = 2
# Samples with an odd size are filled up with a zero byte at this position. Small
# numbers compress better, so it goes above the lowest byte since version 2.
PAD_AT = {1: 0, 2: 1}
SILENCE = 0x8000
MIN_SIDE = 64  # raw converters tend to reject tiny pictures


def _to_words(data: bytes, kind: str, channels: int, width: int) -> np.ndarray:
    """Return uint16 words, shape (frames, channels, words), low word first."""
    samples = np.frombuffer(data, np.uint8).reshape(-1, width)
    if width & 1:
        samples = np.insert(samples, PAD_AT[VERSION], 0, axis=1)
    words = np.ascontiguousarray(samples).view("<u2").astype(np.uint16)
    if kind == "int":
        words[:, -1] ^= SILENCE
    elif kind == "float":
        negative = words[:, -1] >= SILENCE
        words[negative] ^= 0xFFFF
        words[~negative, -1] ^= SILENCE
    return words.reshape(-1, channels, (width + 1) // 2)


def _from_words(words: np.ndarray, kind: str, width: int, version: int) -> bytes:
    words = words.reshape(-1, words.shape[-1]).copy()
    if kind == "int":
        words[:, -1] ^= SILENCE
    elif kind == "float":
        negative = words[:, -1] < SILENCE
        words[negative] ^= 0xFFFF
        words[~negative, -1] ^= SILENCE
    raw = words.astype("<u2").view(np.uint8)
    if width & 1:
        raw = np.delete(raw, PAD_AT[version], axis=1)
    return raw.tobytes()


def encode(sound: bytes, width: Optional[int] = None, preview: bool = True) -> bytes:
    """Convert a sound (WAV, FLAC, AIFF, MP3 or M4A) to a DNG file.

    `width` is the picture width in pixels, rounded up to a multiple of 16.
    Without `preview`, the file is slightly smaller but file browsers show nothing.
    """
    wav_bytes = sounds.to_wav(sound)
    info = wav.parse(wav_bytes)
    words = _to_words(
        wav_bytes[info.start : info.end], info.kind, info.channels, info.sample_bytes
    )
    frames, channels, depth = words.shape
    planes = channels * depth

    if width is None:
        width = max(MIN_SIDE, math.ceil(math.sqrt(1.5 * frames * planes)))
    if not MIN_SIDE <= width <= dng.MAX_SIDE:
        raise Ds2pError(f"width must be between {MIN_SIDE} and {dng.MAX_SIDE}")
    width = math.ceil(width / 16) * 16
    rows = max(math.ceil(frames / width), math.ceil(MIN_SIDE / planes))
    # Planes start on a tile, because sounds and noise compress best separately.
    tile = min(dng.tile_rows(width), math.ceil(rows / 16) * 16)
    rows = math.ceil(rows / tile) * tile
    if rows * planes > dng.MAX_SIDE:
        raise Ds2pError("picture would be too tall; use a larger width")

    pixels = np.zeros((planes, rows * width), np.uint16)
    white = 0xFF if info.sample_bytes == 1 else 0xFFFF
    pixels[:channels] = (white + 1) // 2  # silence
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
    preview_side = dng.PREVIEW_SIDE if preview else 1
    return dng.write(
        pixels.reshape(planes * rows, width), private, tile, white, preview_side
    )


def decode(dng_bytes: bytes, verify: bool = True) -> bytes:
    """Restore the sound from a DNG made by `encode`, as WAV.

    Raises ChecksumError if the result differs from the original, unless
    `verify` is false (useful for listening to a picture edited on purpose).
    """
    pixels, private = dng.read(dng_bytes)
    if not private.startswith(MAGIC):
        raise NoSoundError()
    try:
        at = len(MAGIC) + 4
        size = struct.unpack_from("<I", private, len(MAGIC))[0]
        meta = json.loads(private[at : at + size])
        if meta["version"] not in PAD_AT:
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
        data = _from_words(words, meta["kind"], meta["sample_bytes"], meta["version"])
        checksum = meta["sha256"]
    except (struct.error, KeyError, TypeError, ValueError) as e:
        raise Ds2pError("ds2p metadata is damaged or does not match the picture") from e

    result = prefix + data + suffix
    if verify and hashlib.sha256(result).hexdigest() != checksum:
        raise ChecksumError("the picture was modified: sound differs from the original")
    return result


def restore_sound(dng_bytes: bytes, verify: bool = True):
    """Like `decode`, but return (file, suffix) in the original format if it was lossless."""
    return sounds.restore(decode(dng_bytes, verify))
