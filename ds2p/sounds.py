"""Convert other sound formats to WAV, and restore the lossless ones.

What a WAV cannot hold (the rest of an AIFF file, or the tags of a FLAC file) is
kept in an extra chunk of the WAV, which other software skips:

    format (4 bytes), size of the first part (4 bytes), first part, second part

The parts are what comes before and after the samples of an AIFF file ("aifb" if
its samples are big-endian, "aifl" if not), or the metadata of a FLAC ("flac").
"""

import io
import struct

import numpy as np

from . import aiff, flac, wav
from .errors import Ds2pError

SOURCE_CHUNK = b"ds2o"
# Pictures and raw photos that use the same container as M4A.
NOT_SOUND = (b"heic", b"heix", b"heim", b"heis", b"hevc", b"mif1", b"msf1", b"avif", b"avis", b"crx ")


def is_mp3(buf: bytes) -> bool:
    if buf[:3] == b"ID3":
        return True
    return (
        len(buf) > 4 and buf[0] == 0xFF and buf[1] & 0xE6 == 0xE2 and buf[1] & 0x18 != 0x08
        and buf[2] >> 4 != 15 and buf[2] & 0x0C != 0x0C
    )


def is_m4a(buf: bytes) -> bool:
    return buf[4:8] == b"ftyp" and buf[8:12] not in NOT_SOUND


def is_sound(buf: bytes) -> bool:
    return any(check(buf) for check in (wav.is_wav, flac.is_flac, aiff.is_aiff, is_mp3, is_m4a))


def to_wav(buf: bytes) -> bytes:
    """Return any supported sound as WAV; a WAV is returned as it is."""
    if wav.is_wav(buf):
        return buf
    if flac.is_flac(buf):
        return _from_flac(buf)
    if aiff.is_aiff(buf):
        return _from_aiff(buf)
    if is_mp3(buf):
        return _decode(buf, "mp3")
    if is_m4a(buf):
        return _decode(buf, "mp4")
    raise Ds2pError("not a supported sound (WAV, FLAC, AIFF, MP3 or M4A)")


def restore(wav_bytes: bytes):
    """Return (file, suffix) in the original format, if `to_wav` changed a lossless one.

    AIFF files are identical to the original. FLAC files have the same sound and
    tags, but may be compressed differently.
    """
    source = next((wav_bytes[a:b] for c, a, b in wav.chunks(wav_bytes) if c == SOURCE_CHUNK), b"")
    if len(source) < 8:
        return wav_bytes, ".wav"
    form, size = struct.unpack_from("<4sI", source)
    first, second = source[8 : 8 + size], source[8 + size :]
    info = wav.parse(wav_bytes)
    data = wav_bytes[info.start : info.end]
    if form in (b"aifb", b"aifl"):
        return first + _swap(data, info.sample_bytes, form == b"aifl") + second, ".aiff"
    if form == b"flac" and info.kind != "float" and info.sample_bytes <= 3:
        samples = integers(data, info.sample_bytes).reshape(-1, info.channels)
        return flac.write(samples, info.rate, info.sample_bytes * 8, like=first), ".flac"
    return wav_bytes, ".wav"


def build(data, kind, channels, rate, width, extra=None):
    """Build a WAV, optionally followed by another chunk (name, content)."""
    tag = wav.FLOAT if kind == "float" else wav.PCM
    try:
        fmt = struct.pack("<HHIIHH", tag, channels, rate, rate * channels * width,
                          channels * width, width * 8)
        parts = [(b"fmt ", fmt), (b"data", data)]
        if extra:
            parts.append(extra)
        body = [b"WAVE"]
        for name, content in parts:
            body += [name, struct.pack("<I", len(content)), content, b"\0" * (len(content) & 1)]
        return b"".join([b"RIFF", struct.pack("<I", sum(map(len, body))), *body])
    except struct.error as e:
        raise Ds2pError("this sound is too long") from e


def _source(form, first, second=b""):
    return SOURCE_CHUNK, form + struct.pack("<I", len(first)) + first + second


def _from_aiff(buf):
    info = aiff.parse(buf)
    return build(
        _swap(buf[info.start : info.end], info.sample_bytes, info.little),
        info.kind, info.channels, info.rate, info.sample_bytes,
        _source(b"aifl" if info.little else b"aifb", buf[: info.start], buf[info.end :]),
    )


def _swap(data, width, little):
    """Convert samples from AIFF to WAV or back."""
    samples = np.frombuffer(data, np.uint8).reshape(-1, width)
    if width == 1:
        return (samples ^ 0x80).tobytes()  # signed in AIFF, unsigned in WAV
    return data if little else samples[:, ::-1].tobytes()


def _from_flac(buf):
    samples, rate, bits = flac.read(buf)
    width = bits // 8
    if width == 1:
        samples = samples + 128
    data = samples.astype("<i4").view(np.uint8).reshape(-1, 4)[:, :width].tobytes()
    blocks = [b for b in flac.split(buf)[0] if b[0] not in (flac.STREAMINFO, flac.SEEKTABLE)]
    tags = flac.join(blocks, b"") if blocks else b""
    return build(data, "int", samples.shape[1], rate, width, _source(b"flac", tags))


def integers(data, width):
    """Return little-endian samples as numbers."""
    raw = np.frombuffer(data, np.uint8).reshape(-1, width)
    if width == 1:
        return raw.astype(np.int32) - 128
    padded = np.zeros((len(raw), 4), np.uint8)
    padded[:, 4 - width :] = raw
    return padded.view("<i4") >> (32 - 8 * width)


def _decode(buf, form):
    """Decode a compressed sound to 16 bits, or 24 if it is lossless (ALAC) and has more."""
    import av

    try:
        with av.open(io.BytesIO(buf), format=form) as file:
            if not file.streams.audio:
                raise Ds2pError("this file contains no sound")
            stream = file.streams.audio[0]
            resampler = None
            parts = []
            for frame in file.decode(stream):
                if resampler is None:
                    deep = frame.format.name.startswith("s32")
                    channels, rate = frame.layout.nb_channels, frame.sample_rate
                    resampler = av.AudioResampler("s32" if deep else "s16", frame.layout, rate)
                parts += [_bytes(f, channels) for f in resampler.resample(frame)]
            if resampler is None:
                raise Ds2pError("this file contains no sound")
            parts += [_bytes(f, channels) for f in resampler.resample(None)]
    except av.FFmpegError as e:
        raise Ds2pError(f"cannot read this sound: {e.strerror or e}") from e
    data = b"".join(parts)
    if deep:
        data = np.frombuffer(data, np.uint8).reshape(-1, 4)[:, 1:].tobytes()
    return build(data, "int", channels, rate, 3 if deep else 2)


def _bytes(frame, channels):
    # The buffer can be larger than the sound in it.
    return bytes(frame.planes[0])[: frame.samples * channels * frame.format.bytes]
