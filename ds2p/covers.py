"""Open sounds and pictures so that data can be hidden in their lowest bits.

Every cover is reduced to the lowest byte of each of its samples or pixels, plus
a function that rebuilds the file around a changed version of those bytes.
"""

import io
import struct
from dataclasses import dataclass
from typing import Callable

import imagecodecs
import numpy as np

from . import aiff, codec, dng, flac, sounds, wav
from .errors import Ds2pError, NoSoundError

CFA = 32803
DNG_VERSION, RAW_DIGEST, NEW_RAW_DIGEST = 50706, 50972, 51111


@dataclass
class Cover:
    low: np.ndarray  # lowest byte of every sample, uint8
    suffix: str  # file type that `build` returns
    build: Callable[[np.ndarray], bytes]


def open_cover(buf: bytes) -> Cover:
    if wav.is_wav(buf):
        return _open_wav(buf)
    if flac.is_flac(buf):
        return _open_flac(buf)
    if aiff.is_aiff(buf):
        return _open_aiff(buf)
    if sounds.is_sound(buf):  # compressed: hiding only works after decoding
        return _open_wav(sounds.to_wav(buf))
    if dng.is_tiff(buf) and DNG_VERSION in dng.directories(buf)[1][0]:
        try:
            sound = codec.decode(buf)
        except NoSoundError:
            return _open_photo(buf)
        # A picture made by ds2p: hide in its sound, so that it still decodes.
        cover = _open_wav(sound)
        width = dng.read(buf)[0].shape[1]
        return Cover(cover.low, ".dng", lambda low: codec.encode(cover.build(low), width))
    return _open_image(buf)


def _open_wav(buf):
    info = wav.parse(buf)

    def build(low):
        out = np.frombuffer(buf, np.uint8).copy()
        out[info.start : info.end : info.sample_bytes] = low
        return out.tobytes()

    # Samples are little-endian, so the lowest byte comes first.
    data = np.frombuffer(buf, np.uint8)
    return Cover(data[info.start : info.end : info.sample_bytes].copy(), ".wav", build)


def _open_aiff(buf):
    info = aiff.parse(buf)
    first = info.start + (0 if info.little else info.sample_bytes - 1)
    place = slice(first, info.end, info.sample_bytes)

    def build(low):
        out = np.frombuffer(buf, np.uint8).copy()
        out[place] = low
        return out.tobytes()

    return Cover(np.frombuffer(buf, np.uint8)[place].copy(), ".aiff", build)


def _open_flac(buf):
    samples, rate, bits = flac.read(buf)

    def build(low):
        return flac.write((samples & ~0xFF) | low.reshape(samples.shape), rate, bits, like=buf)

    return Cover((samples & 0xFF).astype(np.uint8).ravel(), ".flac", build)


def _open_image(buf):
    from PIL import Image, ImageOps

    try:
        with Image.open(io.BytesIO(buf)) as image:
            # Phones store extra pictures, e.g. for HDR, after the main one (MPO).
            if getattr(image, "n_frames", 1) > 1 and image.format != "MPO":
                raise Ds2pError("animated or multi-page pictures cannot be used as cover")
            profile = image.info.get("icc_profile")
            image = ImageOps.exif_transpose(image)
            if image.mode in ("P", "PA"):
                image = image.convert("RGBA" if image.has_transparency_data else "RGB")
            elif image.mode in ("CMYK", "YCbCr", "LAB", "HSV"):
                image = image.convert("RGB")
                profile = None  # described the previous colours
            elif image.mode == "1":
                image = image.convert("L")
            elif image.mode not in ("L", "LA", "RGB", "RGBA"):
                raise Ds2pError(f"unsupported picture type ({image.mode})")
            mode = image.mode
            pixels = np.array(image)
    except (OSError, SyntaxError, ValueError, Image.DecompressionBombError) as e:
        raise Ds2pError("cover is not a supported sound or picture") from e
    colours = pixels.reshape(*pixels.shape[:2], -1)
    colours = colours[..., :-1] if mode.endswith("A") else colours  # keep transparency

    def build(low):
        colours[:] = low.reshape(colours.shape)
        out = io.BytesIO()
        Image.fromarray(pixels).save(out, "PNG", icc_profile=profile)
        return out.getvalue()

    return Cover(colours.ravel().copy(), ".png", build)


def _open_photo(buf):
    """Open the raw image of a camera DNG, keeping its layout and compression."""
    order, ifds, entries = dng.directories(buf)
    index = next(
        (i for i, ifd in enumerate(ifds)
         if ifd.get(dng.PHOTOMETRIC, [0])[0] in (CFA, dng.LINEAR_RAW)
         and ifd.get(dng.SUBFILE, [0]) == [0]),
        None,
    )
    if index is None:
        raise Ds2pError("DNG has no raw image")
    raw = ifds[index]
    tiled = dng.TILE_OFFSETS in raw
    offset_tag, count_tag = (
        (dng.TILE_OFFSETS, dng.TILE_COUNTS) if tiled
        else (dng.STRIP_OFFSETS, dng.STRIP_COUNTS)
    )
    compression = raw.get(dng.COMPRESSION, [1])[0]
    bits = set(raw.get(dng.BITS, [1]))
    places = list(zip(raw.get(offset_tag, []), raw.get(count_tag, [])))
    if not places or any(at + n > len(buf) for at, n in places):
        raise Ds2pError("DNG file is damaged or incomplete")

    if compression == dng.UNCOMPRESSED and bits == {16}:
        dtype = np.dtype(order + "u2")
        blocks = [np.frombuffer(buf, dtype, n // 2, at).astype(np.uint16) for at, n in places]

        def pack(block, _):
            return block.astype(dtype).tobytes()
    elif compression == dng.JPEG:
        packed = [buf[at : at + n] for at, n in places]
        depths = [_lossless_depth(p) for p in packed]
        try:
            with dng.threads() as pool:
                blocks = list(pool.map(imagecodecs.jpeg_decode, packed))
        except imagecodecs.JpegError as e:
            raise Ds2pError(f"cannot read the raw image of this DNG: {e}") from e

        def pack(block, number):
            return imagecodecs.jpeg_encode(
                np.ascontiguousarray(block), lossless=True, predictor=1,
                bitspersample=depths[number],
                # Any name will do, as long as no conversion happens.
                **({"colorspace": "RGB", "outcolorspace": "RGB"}
                   if block.ndim == 3 and block.shape[2] == 3 else {}),
            )
    else:
        raise Ds2pError(
            f"DNGs of this type cannot be used as cover (compression {compression}, "
            f"{max(bits)}-bit); only 16-bit uncompressed or lossless JPEG"
        )

    low = np.concatenate([(b & 0xFF).astype(np.uint8).ravel() for b in blocks])

    def build(low):
        parts = np.split(low, np.cumsum([b.size for b in blocks])[:-1])

        def rebuild(number):
            block = blocks[number]
            changed = (block & ~np.array(0xFF, block.dtype)) | parts[number].reshape(block.shape)
            return pack(changed.astype(block.dtype), number)

        with dng.threads() as pool:
            new = list(pool.map(rebuild, range(len(blocks))))
        out, offsets = _replace_blocks(buf, places, new)
        dng.patch(out, order, entries[index][offset_tag], offsets)
        dng.patch(out, order, entries[index][count_tag], [len(b) for b in new])
        # Checksums of the raw image would make raw converters report damage.
        dng.remove_tags(out, order, {RAW_DIGEST, NEW_RAW_DIGEST})
        return bytes(out)

    return Cover(low, ".dng", build)


def _lossless_depth(jpeg):
    """Return the bits per sample of a lossless JPEG."""
    pos = 2
    while pos + 5 <= len(jpeg) and jpeg[pos] == 0xFF:
        marker, size = struct.unpack_from(">BH", jpeg, pos + 1)
        if marker == 0xC3:
            return jpeg[pos + 4]
        if 0xC0 <= marker <= 0xCF and marker != 0xC4:
            break
        pos += 2 + size
    raise Ds2pError("the raw image of this DNG is not compressed losslessly")


def _replace_blocks(buf, places, blocks):
    """Put new blocks where the old ones were, and the rest at the end."""
    out = bytearray(buf)
    room = []  # [start, end] of merged old blocks
    for at, size in sorted(places):
        out[at : at + size] = bytes(size)
        if room and at <= room[-1][1] + 16:  # small gaps are only alignment
            room[-1][1] = max(room[-1][1], at + size)
        else:
            room.append([at, at + size])
    if len(buf) - room[-1][1] < 16:
        del out[room.pop()[0] :]  # the last blocks may grow freely

    offsets = []
    for block in blocks:
        spot = next((r for r in room if r[1] - r[0] >= len(block)), None)
        if spot:
            at = spot[0]
            out[at : at + len(block)] = block
            spot[0] = min(spot[1], (at + len(block) + 1) & ~1)
        else:
            out += bytes(len(out) & 1)
            at = len(out)
            out += block
        offsets.append(at)
    if len(out) > 0xFFFFFFFF:
        raise Ds2pError("the DNG would exceed 4 GB")
    return out, offsets
