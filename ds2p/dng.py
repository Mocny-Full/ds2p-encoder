"""Minimal DNG (TIFF) reader and writer for one 16-bit monochrome raw image."""

import struct

import numpy as np

from .errors import Ds2pError

MAX_SIDE = 65000  # Adobe's limit for a DNG side
PREVIEW_SIDE = 1024

BYTE, ASCII, SHORT, LONG = 1, 2, 3, 4
_SIZES = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 6: 1, 7: 1, 8: 2, 9: 4, 10: 8, 11: 4, 12: 8, 13: 4}

WIDTH, HEIGHT, BITS, COMPRESSION, PHOTOMETRIC = 256, 257, 258, 259, 262
STRIP_OFFSETS, SAMPLES_PER_PIXEL, STRIP_COUNTS = 273, 277, 279
SUB_IFDS, PRIVATE_DATA = 330, 50740
LINEAR_RAW = 34892


def _image_tags(image, offset, subfile, photometric):
    height, width = image.shape
    return {
        254: (LONG, [subfile]),
        WIDTH: (LONG, [width]),
        HEIGHT: (LONG, [height]),
        BITS: (SHORT, [image.dtype.itemsize * 8]),
        COMPRESSION: (SHORT, [1]),
        PHOTOMETRIC: (SHORT, [photometric]),
        STRIP_OFFSETS: (LONG, [offset]),
        SAMPLES_PER_PIXEL: (SHORT, [1]),
        278: (LONG, [height]),  # RowsPerStrip
        STRIP_COUNTS: (LONG, [image.nbytes]),
        284: (SHORT, [1]),  # PlanarConfiguration
    }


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


def _preview(pixels):
    """Shrink to an 8-bit, gamma-encoded picture for file browsers."""
    step = -(-max(pixels.shape) // PREVIEW_SIDE)
    linear = pixels[::step, ::step] / 65535
    return np.rint(255 * linear ** (1 / 2.2)).astype(np.uint8)


def write(pixels: np.ndarray, private: bytes) -> bytes:
    preview = _preview(pixels)

    def layout(sub_at, preview_at, raw_at):
        main = _image_tags(preview, preview_at, 1, 1)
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
        raw = _image_tags(pixels, raw_at, 0, LINEAR_RAW)
        raw[50714] = (SHORT, [0])  # BlackLevel
        raw[50717] = (LONG, [65535])  # WhiteLevel
        return _pack_ifd(main, 8), _pack_ifd(raw, sub_at)

    # Directory sizes do not depend on the offsets, so measure first.
    main, sub = layout(0, 0, 0)
    sub_at = 8 + len(main)
    preview_at = sub_at + len(sub)
    raw_at = (preview_at + preview.nbytes + 15) & ~15
    if raw_at + pixels.nbytes > 0xFFFFFFFF:
        raise Ds2pError("audio is too long: the DNG would exceed 4 GB")
    main, sub = layout(sub_at, preview_at, raw_at)

    head = b"II*\0" + struct.pack("<I", 8) + main + sub + preview.tobytes()
    return b"".join([head.ljust(raw_at, b"\0"), pixels.astype("<u2").tobytes()])


def read(buf: bytes):
    """Return (pixels, private data) of a DNG with uncompressed 16-bit raw data."""
    order = {b"II": "<", b"MM": ">"}.get(buf[:2])
    try:
        if order is None or struct.unpack_from(order + "H", buf, 2)[0] != 42:
            raise Ds2pError("not a DNG file")
        main = _read_ifd(buf, order, struct.unpack_from(order + "I", buf, 4)[0])
        if PRIVATE_DATA not in main:
            raise Ds2pError("this DNG contains no ds2p sound data")
        ifds = [main] + [_read_ifd(buf, order, at) for at in main.get(SUB_IFDS, [])]
        raw = next((i for i in ifds if i.get(PHOTOMETRIC) == [LINEAR_RAW]), None)
        if raw is None:
            raise Ds2pError("DNG has no monochrome raw image")
        if (raw[COMPRESSION], raw[BITS], raw[SAMPLES_PER_PIXEL]) != ([1], [16], [1]):
            raise Ds2pError(
                "raw image was re-compressed or converted by other software; "
                "only uncompressed 16-bit monochrome data can be decoded"
            )
        strips = b"".join(
            buf[at : at + n] for at, n in zip(raw[STRIP_OFFSETS], raw[STRIP_COUNTS])
        )
        width, height = raw[WIDTH][0], raw[HEIGHT][0]
    except (struct.error, KeyError, IndexError) as e:
        raise Ds2pError("DNG file is damaged or incomplete") from e
    if len(strips) != width * height * 2:
        raise Ds2pError("DNG file is damaged or incomplete")
    pixels = np.frombuffer(strips, order + "u2").astype(np.uint16)
    return pixels.reshape(height, width), main[PRIVATE_DATA]


def _read_ifd(buf, order, offset):
    tags = {}
    for i in range(struct.unpack_from(order + "H", buf, offset)[0]):
        at = offset + 2 + 12 * i
        tag, kind, count = struct.unpack_from(order + "HHI", buf, at)
        size = _SIZES.get(kind, 1) * count
        at = at + 8 if size <= 4 else struct.unpack_from(order + "I", buf, at + 8)[0]
        if kind in (SHORT, LONG, 13):
            if at + size > len(buf):
                raise Ds2pError("DNG file is damaged or incomplete")
            code = "H" if kind == SHORT else "I"
            tags[tag] = list(struct.unpack_from(f"{order}{count}{code}", buf, at))
        else:
            tags[tag] = buf[at : at + size]
    return tags
