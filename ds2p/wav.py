"""Locate the sample data inside a RIFF/WAVE (or RF64) file."""

import struct
from dataclasses import dataclass

from .errors import Ds2pError

PCM, FLOAT, EXTENSIBLE = 1, 3, 0xFFFE


@dataclass
class Wav:
    kind: str  # "uint" (8-bit PCM), "int" or "float"
    channels: int
    rate: int
    sample_bytes: int
    start: int  # byte range of whole sample frames in the file
    end: int


def is_wav(buf: bytes) -> bool:
    return len(buf) >= 12 and buf[:4] in (b"RIFF", b"RF64") and buf[8:12] == b"WAVE"


def chunks(buf: bytes):
    """Yield (id, start, end) of every chunk, cut off at the end of the file."""
    if not is_wav(buf):
        raise Ds2pError("not a WAV file")
    data64 = None
    pos = 12
    while pos + 8 <= len(buf):
        chunk, size = struct.unpack_from("<4sI", buf, pos)
        pos += 8
        if chunk == b"ds64" and pos + 16 <= len(buf):
            data64 = struct.unpack_from("<Q", buf, pos + 8)[0]
        elif chunk == b"data" and size == 0xFFFFFFFF and data64 is not None:
            size = data64
        # Streamed or truncated files may claim more data than they have.
        yield chunk, pos, min(pos + size, len(buf))
        pos += size + (size & 1)


def parse(buf: bytes) -> Wav:
    fmt = None
    for chunk, start, end in chunks(buf):
        if chunk == b"fmt ":
            fmt = buf[start:end]
        elif chunk == b"data":
            if fmt is None:
                raise Ds2pError("WAV has no format chunk before its data")
            return _describe(fmt, start, end - start)
    raise Ds2pError("WAV has no data chunk")


def _describe(fmt: bytes, start: int, size: int) -> Wav:
    if len(fmt) < 16:
        raise Ds2pError("WAV format chunk is too short")
    tag, channels, rate, _, align, _ = struct.unpack_from("<HHIIHH", fmt)
    if tag == EXTENSIBLE and len(fmt) >= 26:
        tag = struct.unpack_from("<H", fmt, 24)[0]
    if channels == 0 or align == 0 or align % channels:
        raise Ds2pError("WAV format chunk is invalid")

    width = align // channels
    if tag == PCM and width in (1, 2, 3, 4):
        kind = "uint" if width == 1 else "int"
    elif tag == FLOAT and width in (4, 8):
        kind = "float"
    else:
        raise Ds2pError(
            f"unsupported WAV encoding (format {tag:#x}, {width * 8}-bit); "
            "only uncompressed PCM and float are supported"
        )
    return Wav(kind, channels, rate, width, start, start + size - size % align)
