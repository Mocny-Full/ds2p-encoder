"""Read and write FLAC files, including their metadata blocks."""

import io

import numpy as np

from .errors import Ds2pError

STREAMINFO, APPLICATION, SEEKTABLE = 0, 2, 3
BLOCK_MAX = (1 << 24) - 1
SUBTYPES = {8: "PCM_S8", 16: "PCM_16", 24: "PCM_24"}


def is_flac(buf: bytes) -> bool:
    return buf[:4] == b"fLaC"


def read(buf: bytes):
    """Return (samples as int32 of shape (frames, channels), rate, bits)."""
    import soundfile

    try:
        with soundfile.SoundFile(io.BytesIO(buf)) as f:
            bits = {name: bits for bits, name in SUBTYPES.items()}[f.subtype]
            samples = f.read(dtype="int32", always_2d=True)
            if len(samples) != f.frames:
                raise Ds2pError("FLAC file is damaged or incomplete")
            return samples >> (32 - bits), f.samplerate, bits
    except (soundfile.LibsndfileError, KeyError) as e:
        raise Ds2pError(f"cannot read this FLAC file: {e}") from e


def write(samples: np.ndarray, rate: int, bits: int, like: bytes = b"") -> bytes:
    """Encode integer samples, with the tags and other metadata of `like`."""
    import soundfile

    if samples.dtype != np.int16:
        samples = samples.astype(np.int32) << (32 - bits)
    out = io.BytesIO()
    try:
        soundfile.write(out, samples, rate, format="FLAC", subtype=SUBTYPES[bits])
    except (soundfile.LibsndfileError, ValueError) as e:
        raise Ds2pError(f"cannot write FLAC at {rate} Hz: {e}") from e
    if not like:
        return out.getvalue()
    blocks, audio = split(out.getvalue())
    old, _ = split(like)
    return join(
        [b for b in blocks if b[0] == STREAMINFO]
        + [b for b in old if b[0] not in (STREAMINFO, SEEKTABLE)],
        audio,
    )


def split(buf: bytes):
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


def join(blocks, audio: bytes) -> bytes:
    parts = [b"fLaC"]
    for number, (kind, body) in enumerate(blocks, 1):
        last = 0x80 if number == len(blocks) else 0
        parts += [bytes([last | kind]), len(body).to_bytes(3, "big"), body]
    return b"".join([*parts, audio])
