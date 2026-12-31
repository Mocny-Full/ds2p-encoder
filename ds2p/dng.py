"""Minimal DNG (TIFF) reader and writer for one 16-bit monochrome raw image.

Pixels are compressed with lossless JPEG, the standard for DNG. It stores the
difference to the pixel on the left, which here is the previous audio sample.
"""

import os
import struct
from concurrent.futures import ThreadPoolExecutor

import imagecodecs
import numpy as np

from .errors import Ds2pError, NoSoundError

MAX_SIDE = 64992  # Adobe allows 65000, tiles need multiples of 16
PREVIEW_SIDE = 256
TILE_PIXELS = 1 << 16  # each tile gets its own code table, so it adapts to the sound

BYTE, ASCII, SHORT, LONG = 1, 2, 3, 4
_SIZES = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 6: 1, 7: 1, 8: 2, 9: 4, 10: 8, 11: 4, 12: 8, 13: 4}

SUBFILE = 254
WIDTH, HEIGHT, BITS, COMPRESSION, PHOTOMETRIC = 256, 257, 258, 259, 262
STRIP_OFFSETS, SAMPLES_PER_PIXEL, STRIP_COUNTS = 273, 277, 279
TILE_WIDTH, TILE_LENGTH, TILE_OFFSETS, TILE_COUNTS = 322, 323, 324, 325
SUB_IFDS, PRIVATE_DATA = 330, 50740
LINEAR_RAW = 34892
UNCOMPRESSED, JPEG = 1, 7


def tile_rows(width: int) -> int:
    """A good tile height for pictures of this width."""
    return -(-TILE_PIXELS // (width * 16)) * 16


def _image_tags(image, blocks, tile, offset, subfile, photometric):
    """Describe an image stored as JPEG tiles, or as is if `tile` is None."""
    height, width = image.shape
    counts = [len(block) for block in blocks]
    offsets = [offset]
    for count in counts[:-1]:
        offsets.append(offsets[-1] + count)
    tags = {
        SUBFILE: (LONG, [subfile]),
        WIDTH: (LONG, [width]),
        HEIGHT: (LONG, [height]),
        BITS: (SHORT, [image.dtype.itemsize * 8]),
        COMPRESSION: (SHORT, [JPEG if tile else UNCOMPRESSED]),
        PHOTOMETRIC: (SHORT, [photometric]),
        SAMPLES_PER_PIXEL: (SHORT, [1]),
        284: (SHORT, [1]),  # PlanarConfiguration
    }
    if tile:
        tags[TILE_WIDTH] = (LONG, [tile[1]])
        tags[TILE_LENGTH] = (LONG, [tile[0]])
        tags[TILE_OFFSETS] = (LONG, offsets)
        tags[TILE_COUNTS] = (LONG, counts)
    else:
        tags[STRIP_OFFSETS] = (LONG, offsets)
        tags[278] = (LONG, [height])  # RowsPerStrip
        tags[STRIP_COUNTS] = (LONG, counts)
    return tags


def threads():
    return ThreadPoolExecutor(min(8, os.cpu_count() or 1))


def _compress(pixels, rows):
    """Return (blocks, tile shape), or one plain block if that is smaller."""
    height, width = pixels.shape
    # LibRaw misreads tiles that extend beyond the picture.
    assert width % 16 == rows % 16 == height % rows == 0

    def tile(top):
        part = pixels[top : top + rows]
        return imagecodecs.jpeg_encode(part, lossless=True, predictor=1, bitspersample=16)

    with threads() as pool:
        blocks = list(pool.map(tile, range(0, height, rows)))
    if sum(map(len, blocks)) < pixels.nbytes:
        return blocks, (rows, width)
    return [pixels.astype("<u2").tobytes()], None


def _pack_ifd(tags, offset):
    """Serialise a directory whose out-of-line values directly follow it."""
    table = struct.pack("<H", len(tags))
    extra = b""
    extra_at = offset + 2 + 12 * len(tags) + 4
    for tag, (kind, value) in sorted(tags.items()):
        if isinstance(value, bytes):
            count, raw = len(value), value
        else:
            count = len(value)
            raw = struct.pack(f"<{count}{'H' if kind == SHORT else 'I'}", *value)
        if len(raw) > 4:
            where = struct.pack("<I", extra_at + len(extra))
            extra += raw + b"\0" * (len(raw) & 1)
        else:
            where = raw.ljust(4, b"\0")
        table += struct.pack("<HHI", tag, kind, count) + where
    return table + b"\0\0\0\0" + extra


def _preview(pixels, white, side):
    """Shrink to an 8-bit, gamma-encoded picture for file browsers."""
    step = -(-max(pixels.shape) // side)
    linear = pixels[::step, ::step] / white
    return np.rint(255 * linear ** (1 / 2.2)).astype(np.uint8)


def write(pixels: np.ndarray, private: bytes, rows: int, white: int, preview_side: int) -> bytes:
    """Build a DNG from tiles of `rows` rows that are as wide as the picture."""
    preview = _preview(pixels, white, preview_side)
    small = [preview.tobytes()]
    blocks, tile = _compress(pixels, rows)

    def layout(sub_at, preview_at, raw_at):
        main = _image_tags(preview, small, None, preview_at, 1, 1)
        main.update({
            271: (ASCII, b"ds2p\0"),  # Make
            272: (ASCII, b"Sound\0"),  # Model
            274: (SHORT, [1]),  # Orientation
            305: (ASCII, b"ds2p-encoder\0"),  # Software
            SUB_IFDS: (LONG, [sub_at]),
            50706: (BYTE, b"\1\4\0\0"),  # DNGVersion
            50707: (BYTE, b"\1\3\0\0"),  # DNGBackwardVersion
            50708: (ASCII, b"ds2p Sound\0"),  # UniqueCameraModel
            PRIVATE_DATA: (BYTE, private),
        })
        raw = _image_tags(pixels, blocks, tile, raw_at, 0, LINEAR_RAW)
        raw[50714] = (SHORT, [0])  # BlackLevel
        raw[50717] = (LONG, [white])  # WhiteLevel
        return _pack_ifd(main, 8), _pack_ifd(raw, sub_at)

    # Offsets are 32-bit, so check before writing any.
    size = sum(map(len, blocks))
    if size + len(private) + preview.nbytes + 16 * len(blocks) + 4096 > 0xFFFFFFFF:
        raise Ds2pError("audio is too long: the DNG would exceed 4 GB")

    # Directory sizes do not depend on the offsets, so measure first.
    main, sub = layout(0, 0, 0)
    sub_at = 8 + len(main)
    preview_at = sub_at + len(sub)
    raw_at = (preview_at + preview.nbytes + 15) & ~15
    main, sub = layout(sub_at, preview_at, raw_at)

    head = b"II*\0" + struct.pack("<I", 8) + main + sub + small[0]
    return b"".join([head.ljust(raw_at, b"\0"), *blocks])


def read(buf: bytes):
    """Return (pixels, private data) of a DNG written by `write`."""
    order = {b"II": "<", b"MM": ">"}.get(buf[:2])
    try:
        if order is None or struct.unpack_from(order + "H", buf, 2)[0] != 42:
            raise Ds2pError("not a DNG file")
        main = _read_ifd(buf, order, struct.unpack_from(order + "I", buf, 4)[0])
        if PRIVATE_DATA not in main:
            raise NoSoundError()
        ifds = [main] + [_read_ifd(buf, order, at) for at in main.get(SUB_IFDS, [])]
        raw = next((i for i in ifds if i.get(PHOTOMETRIC) == [LINEAR_RAW]), None)
        if raw is None:
            raise Ds2pError("DNG has no monochrome raw image")
        pixels = _read_pixels(buf, order, raw)
    except (struct.error, KeyError, IndexError, ZeroDivisionError) as e:
        raise Ds2pError("DNG file is damaged or incomplete") from e
    return pixels, main[PRIVATE_DATA]


def _read_pixels(buf, order, raw):
    width, height = raw[WIDTH][0], raw[HEIGHT][0]
    layout = raw[COMPRESSION][0], raw[BITS], raw[SAMPLES_PER_PIXEL]
    if layout == (UNCOMPRESSED, [16], [1]) and STRIP_OFFSETS in raw:
        strips = b"".join(
            buf[at : at + n] for at, n in zip(raw[STRIP_OFFSETS], raw[STRIP_COUNTS])
        )
        if len(strips) != width * height * 2:
            raise Ds2pError("DNG file is damaged or incomplete")
        pixels = np.frombuffer(strips, order + "u2").astype(np.uint16)
        return pixels.reshape(height, width)
    if layout != (JPEG, [16], [1]) or TILE_OFFSETS not in raw:
        raise Ds2pError("raw image was converted by other software and cannot be decoded")

    shape = raw[TILE_LENGTH][0], raw[TILE_WIDTH][0]
    across, down = -(-width // shape[1]), -(-height // shape[0])
    tiles = list(zip(raw[TILE_OFFSETS], raw[TILE_COUNTS]))
    # Check the ends of the tiles before reserving memory for the picture.
    if len(tiles) != across * down or any(at + n > len(buf) for at, n in tiles):
        raise Ds2pError("DNG file is damaged or incomplete")
    pixels = np.empty((height, width), np.uint16)

    def fill(index):
        at, count = tiles[index]
        tile = imagecodecs.jpeg_decode(buf[at : at + count])
        if tile.shape != shape or tile.dtype != np.uint16:
            raise Ds2pError("raw image was converted by other software and cannot be decoded")
        top, left = index // across * shape[0], index % across * shape[1]
        part = pixels[top : top + shape[0], left : left + shape[1]]
        part[:] = tile[: part.shape[0], : part.shape[1]]

    try:
        with threads() as pool:
            list(pool.map(fill, range(len(tiles))))
    except imagecodecs.JpegError as e:
        raise Ds2pError("DNG file is damaged or incomplete") from e
    return pixels


def is_tiff(buf: bytes) -> bool:
    return buf[:4] in (b"II*\0", b"MM\0*")


def directories(buf: bytes):
    """Return the byte order, and the tags and entries of IFD 0 and its sub-IFDs."""
    order = "<" if buf[:2] == b"II" else ">"
    try:
        places = [struct.unpack_from(order + "I", buf, 4)[0]]
        places += _read_ifd(buf, order, places[0]).get(SUB_IFDS, [])
        return (
            order,
            [_read_ifd(buf, order, at) for at in places],
            [_entries(buf, order, at) for at in places],
        )
    except struct.error as e:
        raise Ds2pError("DNG file is damaged or incomplete") from e


def patch(out: bytearray, order: str, entry, values) -> None:
    """Overwrite the numbers of a tag with as many new ones."""
    kind, count, at = entry
    code = "H" if kind == SHORT else "I"
    try:
        struct.pack_into(f"{order}{count}{code}", out, at, *values)
    except struct.error as e:
        raise Ds2pError("this DNG has no room for larger image blocks") from e


def remove_tags(out: bytearray, order: str, tags) -> None:
    """Remove tags from the first directory without moving anything else."""
    at = struct.unpack_from(order + "I", out, 4)[0]
    count = struct.unpack_from(order + "H", out, at)[0]
    end = at + 2 + 12 * count
    entries = [bytes(out[i : i + 12]) for i in range(at + 2, end, 12)]
    kept = [e for e in entries if struct.unpack_from(order + "H", e)[0] not in tags]
    new = struct.pack(order + "H", len(kept)) + b"".join(kept) + bytes(out[end : end + 4])
    out[at : end + 4] = new.ljust(end + 4 - at, b"\0")


def _entries(buf, order, offset):
    """Return {tag: (type, count, position of the value)}."""
    entries = {}
    for i in range(struct.unpack_from(order + "H", buf, offset)[0]):
        at = offset + 2 + 12 * i
        tag, kind, count = struct.unpack_from(order + "HHI", buf, at)
        inline = _SIZES.get(kind, 1) * count <= 4
        entries[tag] = kind, count, (
            at + 8 if inline else struct.unpack_from(order + "I", buf, at + 8)[0]
        )
    return entries


def _read_ifd(buf, order, offset):
    tags = {}
    for tag, (kind, count, at) in _entries(buf, order, offset).items():
        size = _SIZES.get(kind, 1) * count
        if kind in (SHORT, LONG, 13):
            if at + size > len(buf):
                raise Ds2pError("DNG file is damaged or incomplete")
            code = "H" if kind == SHORT else "I"
            tags[tag] = list(struct.unpack_from(f"{order}{count}{code}", buf, at))
        else:
            tags[tag] = buf[at : at + size]
    return tags
