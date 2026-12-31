"""Hide any file or text in the lowest bits of a sound or picture.

A header in the lowest bit of the first samples says how many bits per sample
the content uses. The content follows directly behind it.
"""

import hashlib
import struct
import zlib
from typing import NamedTuple, Optional

import numpy as np

from . import codec, crypt, direct, wav
from .covers import open_cover
from .errors import ChecksumError, Ds2pError, PasswordError
from .photo import photo_suffix

MODES = (1, 2, 3)
HEADER = struct.Struct("<4sBBQ32s")  # magic, bits, packing, size, SHA-256
HEADER_SAMPLES = HEADER.size * 8
MAGIC = b"ds2s"
PLAIN, ZLIB, PICTURE = 0, 1, 2
ENCRYPTED = 3  # the actual packing is the first encrypted byte


class Hidden(NamedTuple):
    data: bytes  # the new file
    suffix: str  # its type, e.g. ".wav"
    bits: int
    used: int  # bytes taken up by the secret
    space: int  # bytes available in this mode


class Secret(NamedTuple):
    data: bytes
    name: str  # empty for text


def _capacity(samples: int, bits: int) -> int:
    return max(0, samples - HEADER_SAMPLES) * bits // 8


def space(cover: bytes) -> dict:
    """Return how many bytes can be hidden in a cover, for each number of bits."""
    samples = open_cover(cover).low.size
    return {bits: _capacity(samples, bits) for bits in MODES}


def pack(secret: bytes, name: str = ""):
    """Return (packing, content) in the smallest form."""
    title = name.encode()[:1000]
    content = struct.pack("<H", len(title)) + title + secret
    options = [(PLAIN, content), (ZLIB, zlib.compress(content, 9))]
    if wav.is_wav(secret):
        try:
            # Pictures compress sound far better than zlib.
            options.append((PICTURE, content[: 2 + len(title)] + codec.encode(secret, preview=False)))
        except Ds2pError:
            pass
    return min(options, key=lambda option: len(option[1]))


def hide(
    cover: bytes,
    secret: bytes,
    name: str = "",
    bits: Optional[int] = None,
    password: Optional[str] = None,
) -> Hidden:
    """Hide a file (or UTF-8 text, if `name` is empty) in a sound or picture.

    `bits` is the number of lowest bits to use per sample: 1, 2 or 3. By default
    it is the smallest that offers enough space. With `password`, the secret and its
    name are encrypted.
    """
    if bits is not None and bits not in MODES:
        raise Ds2pError("bits must be 1, 2 or 3")
    opened = open_cover(cover)
    low = opened.low
    packing, content = pack(secret, name)

    size = len(content) + (1 + crypt.OVERHEAD if password is not None else 0)
    fitting = [m for m in MODES if size <= _capacity(low.size, m)]
    if low.size < HEADER_SAMPLES or not fitting or (bits and bits < fitting[0]):
        message = (f"not enough space: the secret needs {size:,} bytes, but "
                   f"{bits or MODES[-1]}-bit mode offers {_capacity(low.size, bits or MODES[-1]):,}")
        if fitting and low.size >= HEADER_SAMPLES:
            message += f" (it would fit with {fitting[0]} bits)"
        raise Ds2pError(message)
    bits = bits or fitting[0]
    if password is not None:
        content = crypt.encrypt(bytes([packing]) + content, password)
        packing = ENCRYPTED

    header = HEADER.pack(MAGIC, bits, packing, len(content), hashlib.sha256(content).digest())
    _put(low[:HEADER_SAMPLES], header, 1)
    _put(low[HEADER_SAMPLES:], content, bits)
    return Hidden(opened.build(low), opened.suffix, bits, len(content), _capacity(low.size, bits))


def reveal(carrier: bytes, password: Optional[str] = None) -> Secret:
    """Return what `hide` has hidden in a sound or picture.

    Raises PasswordError if the secret is encrypted and `password` is missing or
    wrong. The password is ignored if the secret is not encrypted.
    """
    for low in _views(carrier):
        if low.size < HEADER_SAMPLES:
            continue
        magic, bits, packing, size, checksum = HEADER.unpack(
            _get(low[:HEADER_SAMPLES], HEADER.size, 1)
        )
        if magic == MAGIC and bits in MODES and size <= _capacity(low.size, bits):
            break
    else:
        raise Ds2pError("nothing is hidden in this file, or it was changed afterwards")
    content = _get(low[HEADER_SAMPLES:], size, bits)
    if hashlib.sha256(content).digest() != checksum:
        raise ChecksumError("the hidden data is damaged: the file was changed after hiding it")
    if packing == ENCRYPTED:
        if password is None:
            raise PasswordError("the hidden data is protected with a password")
        content = crypt.decrypt(content, password)
        packing, content = content[0], content[1:]
    try:
        if packing == ZLIB:
            content = zlib.decompress(content)
        start = 2 + struct.unpack_from("<H", content)[0]
        name, data = content[2:start].decode(errors="replace"), content[start:]
    except (zlib.error, struct.error) as e:
        raise Ds2pError("the hidden data is damaged") from e
    return Secret(codec.decode(data) if packing == PICTURE else data, name)


def _views(carrier):
    """Yield the lowest bytes in every order in which data can be hidden in them.

    Pictures can become sounds directly and the other way round, with the same bytes
    in a different order.
    """
    yield open_cover(carrier).low
    try:
        yield from _converted_views(carrier)
    except Ds2pError:
        pass  # not convertible, so nothing can be hidden this way


def _converted_views(carrier):
    if direct.is_direct(carrier):
        yield open_cover(direct.sound_to_picture(carrier)).low
    elif photo_suffix(carrier) == ".png":
        for mono in (False, True):
            yield open_cover(direct.picture_to_sound(carrier, mono=mono)).low


def _put(low, data, bits):
    stream = np.unpackbits(np.frombuffer(data, np.uint8))
    stream = np.append(stream, np.zeros(-len(stream) % bits, np.uint8)).reshape(-1, bits)
    values = np.zeros(len(stream), np.uint8)
    for column in stream.T:
        values = values << 1 | column
    part = low[: len(values)]
    part[:] = part >> bits << bits | values


def _get(low, size, bits):
    part = low[: -(-size * 8 // bits)]
    stream = np.stack([part >> shift & 1 for shift in reversed(range(bits))], axis=1)
    return np.packbits(stream.ravel()[: size * 8]).tobytes()
