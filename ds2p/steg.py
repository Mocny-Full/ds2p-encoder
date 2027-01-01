"""Hide any file or text in the lowest bits of a sound or picture.

A header in the lowest bit of the first samples says how many bits per sample
the content uses. The content follows directly behind it.

Up to three secrets fit into one file, each on bits of its own. The header of a secret
is then in the lowest bit that the secret uses.
"""

import hashlib
import struct
import zlib
from typing import Iterable, List, NamedTuple, Optional, Sequence, Tuple, Union

import numpy as np

from . import codec, crypt, direct, wav
from .covers import open_cover
from .errors import ChecksumError, Ds2pError, PasswordError

MODES = (1, 2, 3)
HEADER = struct.Struct("<4sBBQ32s")  # magic, bits, packing, size, SHA-256
HEADER_SAMPLES = HEADER.size * 8
MAGIC = b"ds2s"
PLAIN, ZLIB, PICTURE = 0, 1, 2
ENCRYPTED = 3  # the actual packing is the first encrypted byte
COMBINATION = 0x10  # plus 1, 2 and 4 for the bits, if these are not just the lowest ones

Bits = Union[int, Iterable[int], None]


class Item(NamedTuple):
    """Something to hide; see `hide`."""

    secret: bytes
    name: str = ""  # empty for text
    bits: Bits = None
    password: Optional[str] = None


class Layer(NamedTuple):
    """Something that is hidden in a file."""

    bits: Tuple[int, ...]
    size: int  # in bytes
    encrypted: bool


class Hidden(NamedTuple):
    data: bytes  # the new file
    suffix: str  # its type, e.g. ".wav"
    bits: int  # how many are used per sample
    used: int  # bytes taken up by the secret
    space: int  # bytes available on these bits
    planes: Tuple[int, ...]  # which bits are used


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
    bits: Bits = None,
    password: Optional[str] = None,
) -> Hidden:
    """Hide a file (or UTF-8 text, if `name` is empty) in a sound or picture.

    `bits` is the number of lowest bits to use per sample: 1, 2 or 3, or a tuple of
    single bits: (1, 3) uses the lowest and the third. By default as few as possible
    of the bits that hold nothing yet are used. With `password`, the secret and its name
    are encrypted.
    """
    return hide_all(cover, [Item(secret, name, bits, password)])[0]


def hide_all(cover: bytes, items: Sequence[Item]) -> List[Hidden]:
    """Hide several secrets at once, each on bits of its own.

    Every result holds the same file. Secrets that the cover holds already are kept.
    """
    if not items:
        raise Ds2pError("there is nothing to hide")
    opened = open_cover(cover)
    low = opened.low
    taken = {bit for layer in _layers(_views(cover, low)) for bit in layer.bits}
    chosen = [None if item.bits is None else _planes(item.bits) for item in items]
    for number, planes in enumerate(chosen):
        others = {bit for other in chosen[:number] + chosen[number + 1 :] for bit in other or ()}
        if planes and taken & set(planes):
            raise Ds2pError(f"{describe(taken & set(planes))} of this file already holds hidden data; "
                            "use other bits or the original file")
        if planes and others & set(planes):
            raise Ds2pError(f"{describe(others & set(planes))} is given to more than one secret")
    taken = taken.union(*filter(None, chosen))

    packed = [pack(item.secret, item.name) for item in items]
    sizes = [len(content) + (1 + crypt.OVERHEAD if item.password is not None else 0)
             for item, (_, content) in zip(items, packed)]
    for number, planes in enumerate(chosen):
        free = [bit for bit in MODES if bit not in taken]
        options = [planes] if planes else [tuple(free[:n]) for n in range(1, len(free) + 1)]
        room = _capacity(low.size, len(options[-1])) if options else 0
        fitting = [o for o in options if sizes[number] <= _capacity(low.size, len(o))]
        if low.size < HEADER_SAMPLES or not fitting:
            raise Ds2pError(_too_small(sizes[number], room, options, planes, low.size, taken))
        chosen[number] = fitting[0]
        taken |= set(fitting[0])

    for item, (packing, content), planes in zip(items, packed, chosen):
        if item.password is not None:
            content = crypt.encrypt(bytes([packing]) + content, item.password)
            packing = ENCRYPTED
        checksum = hashlib.sha256(content).digest()
        header = HEADER.pack(MAGIC, _code(planes), packing, len(content), checksum)
        _put(low[:HEADER_SAMPLES], header, planes[:1])
        _put(low[HEADER_SAMPLES:], content, planes)
    data = opened.build(low)
    return [Hidden(data, opened.suffix, len(planes), size, _capacity(low.size, len(planes)), planes)
            for planes, size in zip(chosen, sizes)]


def _too_small(size, room, options, planes, samples, taken):
    if not options:
        return "all three bits of this file already hold something"
    message = f"not enough space: the secret needs {size:,} bytes, but {describe(options[-1])} "
    message += f"{'offers' if len(options[-1]) == 1 else 'offer'} {room:,}"
    if planes:
        more = next((n for n in range(len(planes) + 1, 4) if size <= _capacity(samples, n)), None)
        if more and samples >= HEADER_SAMPLES:
            message += f" (it would fit with {more} bits)"
    return message


def describe(bits) -> str:
    """Return e.g. "bit 1" or "bits 1 and 3"."""
    numbers = [str(bit) for bit in sorted(bits)]
    if len(numbers) == 1:
        return f"bit {numbers[0]}"
    return f"bits {', '.join(numbers[:-1])} and {numbers[-1]}"


def find(carrier: bytes) -> List[Layer]:
    """List everything that is hidden in a file, without opening it."""
    return [layer.info for layer in _layers(_views(carrier))]


def reveal(carrier: bytes, password: Optional[str] = None, bits: Bits = None) -> Secret:
    """Return what `hide` has hidden in a sound or picture.

    If there are several secrets, this is the one that uses `bits`, or the lowest bit.

    Raises PasswordError if the secret is encrypted and `password` is missing or
    wrong. The password is ignored if the secret is not encrypted.
    """
    layers = _layers(_views(carrier))
    if not layers:
        raise Ds2pError("nothing is hidden in this file, or it was changed afterwards")
    if bits is not None:
        planes = _planes(bits)
        layers = [layer for layer in layers if layer.bits == planes]
        if not layers:
            raise Ds2pError(f"nothing is hidden on {describe(planes)} of this file alone")
    return _open(layers[0], password)


def _open(layer, password):
    packing = layer.packing
    content = _get(layer.low[HEADER_SAMPLES:], layer.info.size, layer.bits)
    if hashlib.sha256(content).digest() != layer.checksum:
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


class _Found(NamedTuple):
    info: Layer
    low: np.ndarray
    packing: int
    checksum: bytes

    @property
    def bits(self):
        return self.info.bits


def _layers(views):
    """Return all secrets in the given orders of the lowest bytes, by their lowest bit."""
    found = {}
    for low in views:
        if low.size < HEADER_SAMPLES:
            continue
        for bit in MODES:
            magic, code, packing, size, checksum = HEADER.unpack(
                _get(low[:HEADER_SAMPLES], HEADER.size, (bit,))
            )
            planes = _decode(code)
            if (magic == MAGIC and planes[:1] == (bit,) and size <= _capacity(low.size, len(planes))
                    and bit not in found):
                found[bit] = _Found(Layer(planes, size, packing == ENCRYPTED), low, packing, checksum)
    return [found[bit] for bit in sorted(found)]


def _planes(bits):
    """Return the single bits that are meant, in order."""
    planes = tuple(range(1, bits + 1)) if isinstance(bits, int) else tuple(sorted(set(bits)))
    if not planes or not set(planes) <= set(MODES):
        raise Ds2pError("bits must be 1, 2 or 3")
    return planes


def _code(planes):
    """Return the byte of the header that says which bits are used."""
    if planes == tuple(range(1, len(planes) + 1)):
        return len(planes)  # as in older versions, which know no other
    return COMBINATION | sum(1 << bit - 1 for bit in planes)


def _decode(code):
    if code in MODES:
        return tuple(range(1, code + 1))
    if code & ~7 != COMBINATION:
        return ()
    return tuple(bit for bit in MODES if code >> bit - 1 & 1)


def _views(carrier, low=None):
    """Yield the lowest bytes in every order in which data can be hidden in them.

    Pictures can become sounds directly and the other way round, with the same bytes
    in a different order.
    """
    yield open_cover(carrier).low if low is None else low
    try:
        yield from direct.other_orders(carrier)
    except Ds2pError:
        pass  # not convertible, so nothing can be hidden this way


def _put(low, data, planes):
    bits = len(planes)
    stream = np.unpackbits(np.frombuffer(data, np.uint8))
    stream = np.append(stream, np.zeros(-len(stream) % bits, np.uint8)).reshape(-1, bits)
    part = low[: len(stream)]
    for bit, column in zip(reversed(planes), stream.T):
        part &= 0xFF ^ 1 << bit - 1
        part |= column << bit - 1


def _get(low, size, planes):
    part = low[: -(-size * 8 // len(planes))]
    stream = np.stack([part >> bit - 1 & 1 for bit in reversed(planes)], axis=1)
    return np.packbits(stream.ravel()[: size * 8]).tobytes()
