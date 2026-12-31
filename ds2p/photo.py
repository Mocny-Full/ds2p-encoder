"""Turn the sensor data of any raw photo into sound, and get the photo back.

The sound alone cannot restore the photo file: its compression, colour data and
metadata are not in the samples. The original file therefore travels in an extra
chunk of the WAV or FLAC, which audio players skip.
"""

import hashlib
import io
import struct
import zlib
from typing import Optional

import numpy as np

from . import wav
from .errors import ChecksumError, Ds2pError

DEFAULT_RATE = 48000
MAX_RATE = 768000
# Both start with the SHA-256 of the photo file, followed by the file itself.
PHOTO_CHUNK = b"ds2p"  # as is
PACKED_CHUNK = b"ds2z"  # compressed with zlib
FLAC_APPLICATION = 2
FLAC_BLOCK_MAX = (1 << 24) - 1


def sonify(
    photo: bytes,
    rate: int = DEFAULT_RATE,
    keep_photo: bool = True,
    flac: bool = False,
    mono: bool = False,
) -> bytes:
    """Convert a raw photo to a stereo 16-bit WAV or FLAC, one sample per pixel.

    The left half of the photo is the left channel, the right half the right.
    With `mono`, whole rows play one after another in a single channel.

    The sound also carries the photo itself for `restore_photo`, unless
    `keep_photo` is false.
    """
    if not 1 <= rate <= MAX_RATE:
        raise Ds2pError(f"sample rate must be between 1 and {MAX_RATE}")
    pixels = _sensor_pixels(photo)
    samples = _normalise(pixels.reshape(-1, 1) if mono else _split(pixels))
    extra = _pack_photo(photo) if keep_photo else None
    return (_flac if flac else _wav)(samples, rate, extra)


def restore_photo(sound: bytes, verify: bool = True) -> bytes:
    """Return the original photo file from a WAV or FLAC made by `sonify`."""
    if is_flac(sound):
        blocks, _ = _flac_blocks(sound)
        apps = [body for kind, body in blocks if kind == FLAC_APPLICATION]
        found = {name: b"".join(b[4:] for b in apps if b[:4] == name)
                 for name in (PHOTO_CHUNK, PACKED_CHUNK)}
    else:
        found = {name: sound[start:end] for name, start, end in wav.chunks(sound)
                 if name in (PHOTO_CHUNK, PACKED_CHUNK)}

    if found.get(PACKED_CHUNK):
        content = found[PACKED_CHUNK]
        try:
            photo = zlib.decompress(content[32:])
        except zlib.error as e:
            raise Ds2pError("the photo stored in this sound is damaged") from e
    elif found.get(PHOTO_CHUNK):
        content = found[PHOTO_CHUNK]
        photo = content[32:]
    else:
        raise Ds2pError("this sound contains no photo to restore")
    if verify and hashlib.sha256(photo).digest() != content[:32]:
        raise ChecksumError("the photo stored in this sound is damaged")
    return photo


def is_flac(buf: bytes) -> bool:
    return buf[:4] == b"fLaC"


def _pack_photo(photo: bytes):
    """Return (chunk name, content), compressed if that is worthwhile."""
    checksum = hashlib.sha256(photo).digest()
    packed = zlib.compress(photo)
    if len(packed) < 0.99 * len(photo):  # most photos are compressed already
        return PACKED_CHUNK, checksum + packed
    return PHOTO_CHUNK, checksum + photo


def _sensor_pixels(photo: bytes) -> np.ndarray:
    """Return the brightness of every pixel, shape (height, width)."""
    import rawpy  # only needed here, and slow to load

    try:
        with rawpy.imread(io.BytesIO(photo)) as raw:
            pixels = raw.raw_image_visible
            if pixels.ndim == 3:  # already demosaiced, e.g. phone "linear" DNGs
                return pixels[..., :3].mean(axis=2, dtype=np.float32)
            return pixels.astype(np.float32)
    except (rawpy.LibRawError, rawpy.NotSupportedError) as e:
        reason = e.args[0] if e.args else e
        if isinstance(reason, bytes):
            reason = reason.decode(errors="replace")
        raise Ds2pError(f"cannot read this raw photo: {reason}") from e


def _split(pixels: np.ndarray) -> np.ndarray:
    """Return the left and right half as channels, shape (samples, 2)."""
    width = pixels.shape[1]
    half = (width + 1) // 2  # both halves get the middle column of an odd width
    return np.stack([pixels[:, :half].ravel(), pixels[:, width - half :].ravel()], axis=1)


def _normalise(pixels: np.ndarray) -> np.ndarray:
    """Centre each channel on silence and scale the loudest pixel to full volume."""
    # Pixels are never negative, which would be an inaudible constant offset
    # that wastes most of the volume range.
    pixels = pixels - pixels.mean(axis=0, dtype=np.float64).astype(np.float32)
    peak = np.abs(pixels).max()
    if peak > 0:
        pixels *= 32767 / peak
    return np.rint(pixels).astype("<i2")


def _wav(samples: np.ndarray, rate: int, extra) -> bytes:
    channels = samples.shape[1]
    fmt = struct.pack("<HHIIHH", 1, channels, rate, rate * channels * 2, channels * 2, 16)
    parts = [(b"fmt ", fmt), (b"data", samples.tobytes())]
    if extra:
        parts.append(extra)

    body = [b"WAVE"]
    for name, content in parts:
        size = len(content)
        body += [name, struct.pack("<I", size & 0xFFFFFFFF), content, b"\0" * (size & 1)]
    total = sum(map(len, body))
    if total > 0xFFFFFFFF:
        raise Ds2pError("photo is too large for a WAV file")
    return b"".join([b"RIFF", struct.pack("<I", total), *body])


def _flac(samples: np.ndarray, rate: int, extra) -> bytes:
    import soundfile

    out = io.BytesIO()
    try:
        soundfile.write(out, samples, rate, format="FLAC", subtype="PCM_16")
    except (soundfile.LibsndfileError, ValueError) as e:
        raise Ds2pError(f"cannot write FLAC at {rate} Hz: {e}") from e
    blocks, audio = _flac_blocks(out.getvalue())
    if extra:
        name, content = extra
        step = FLAC_BLOCK_MAX - len(name)
        blocks += [(FLAC_APPLICATION, name + content[i : i + step])
                   for i in range(0, len(content), step)]
    parts = [b"fLaC"]
    for number, (kind, body) in enumerate(blocks, 1):
        last = 0x80 if number == len(blocks) else 0
        parts += [bytes([last | kind]), len(body).to_bytes(3, "big"), body]
    return b"".join([*parts, audio])


def _flac_blocks(buf: bytes):
    """Split a FLAC file into its metadata blocks [(type, content)] and audio."""
    blocks = []
    pos, last = 4, False
    while not last:
        if pos + 4 > len(buf):
            raise Ds2pError("FLAC file is damaged or incomplete")
        last, kind = buf[pos] >= 0x80, buf[pos] & 0x7F
        end = pos + 4 + int.from_bytes(buf[pos + 1 : pos + 4], "big")
        blocks.append((kind, buf[pos + 4 : end]))
        pos = end
    return blocks, buf[pos:]
