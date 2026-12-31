"""Locate the sample data inside an AIFF or AIFF-C file."""

import math
import struct
from dataclasses import dataclass

from .errors import Ds2pError

# compression type -> (kind, little-endian)
TYPES = {
    b"NONE": ("int", False), b"twos": ("int", False), b"sowt": ("int", True),
    b"in24": ("int", False), b"in32": ("int", False),
    b"fl32": ("float", False), b"FL32": ("float", False),
    b"fl64": ("float", False), b"FL64": ("float", False),
}


@dataclass
class Aiff:
    kind: str  # "int" (signed, even with 8 bits) or "float"
    little: bool
    channels: int
    rate: int
    sample_bytes: int
    start: int  # byte range of whole sample frames in the file
    end: int


def is_aiff(buf: bytes) -> bool:
    return buf[:4] == b"FORM" and buf[8:12] in (b"AIFF", b"AIFC")


def parse(buf: bytes) -> Aiff:
    common = sound = None
    pos = 12
    while pos + 8 <= len(buf):
        chunk, size = struct.unpack_from(">4sI", buf, pos)
        pos += 8
        if chunk == b"COMM":
            common = buf[pos : pos + size]
        elif chunk == b"SSND" and pos + 8 <= len(buf):
            offset = struct.unpack_from(">I", buf, pos)[0]
            end = min(pos + size, len(buf))
            sound = min(pos + 8 + offset, end), end
        pos += size + (size & 1)
    if common is None or len(common) < 18 or sound is None:
        raise Ds2pError("AIFF file is damaged or has no sound")

    channels, _, bits, exponent, mantissa = struct.unpack_from(">HIHHQ", common)
    form = common[18:22] if buf[8:12] == b"AIFC" else b"NONE"
    if form not in TYPES:
        raise Ds2pError("unsupported AIFF compression; only PCM and float are supported")
    kind, little = TYPES[form]
    width = (bits + 7) // 8
    if channels == 0 or width not in ((1, 2, 3, 4) if kind == "int" else (4, 8)):
        raise Ds2pError(f"unsupported AIFF encoding ({bits}-bit)")
    rate = round(math.ldexp(mantissa, min(exponent, 0x4100) - 16383 - 63))
    if not 0 < rate < 1 << 32:
        raise Ds2pError("AIFF file has an invalid sample rate")
    start, end = sound
    end -= (end - start) % (width * channels)
    return Aiff(kind, little, channels, rate, width, start, end)
