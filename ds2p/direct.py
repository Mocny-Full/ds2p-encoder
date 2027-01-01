"""Turn a picture into sound that is the picture, and rebuild the picture from the sound.

Every value of every pixel becomes one 8-bit sample: first all of red, then green,
blue and transparency. Nothing else is stored apart from the size of the picture, so
whatever happens to the sound happens to the picture.

In stereo, the left channel holds the left half of every row and the right channel the
right half. The middle column of an odd width follows at the end, in both by turns.

The size is a comment in the sound ("ds2p-picture 1 640x480x3 stereo"), because many
sound editors keep comments but drop everything they do not know.
"""

import io
import re
import struct

import numpy as np

from . import flac as flac_format
from . import sounds, wav
from .errors import Ds2pError
from .photo import DEFAULT_RATE, MAX_RATE, is_picture, photo_suffix

SIZE = re.compile(rb"ds2p-picture 1 (\d{1,6})x(\d{1,6})x([1-4]) (mono|stereo)")
COMMENTS = (b"LIST", b"id3 ", b"ID3 ", sounds.SOURCE_CHUNK)
VORBIS_COMMENT = 4
SILENCE = 128


def picture_to_sound(
    picture: bytes, rate: int = DEFAULT_RATE, flac: bool = False, mono: bool = False
) -> bytes:
    """Convert a JPEG or PNG to a WAV or FLAC that `sound_to_picture` can turn back."""
    if not 1 <= rate <= MAX_RATE:
        raise Ds2pError(f"sample rate must be between 1 and {MAX_RATE}")
    if not is_picture(picture):
        raise Ds2pError("only JPEG and PNG pictures can be turned into sound directly")
    pixels = _read(picture)
    height, width, colours = pixels.shape
    channels = 1 if mono else 2
    samples = _samples(pixels, mono)
    size = f"ds2p-picture 1 {width}x{height}x{colours} {'mono' if mono else 'stereo'}".encode()

    if flac:
        signed = samples.reshape(-1, channels).astype(np.int32) - SILENCE
        blocks, audio = flac_format.split(flac_format.write(signed, rate, 8))
        comment = b"COMMENT=" + size
        content = struct.pack("<I4sII", 4, b"ds2p", 1, len(comment)) + comment
        blocks = [b for b in blocks if b[0] == flac_format.STREAMINFO]
        return flac_format.join([*blocks, (VORBIS_COMMENT, content)], audio)
    text = size + b"\0" * (2 - len(size) % 2)
    info = b"INFOICMT" + struct.pack("<I", len(text)) + text
    return sounds.build(samples.tobytes(), "uint", channels, rate, 1, (b"LIST", info))


def is_direct(sound: bytes) -> bool:
    """Tell whether this is a sound made by `picture_to_sound`."""
    return _size(sound) is not None


def sound_to_picture(sound: bytes) -> bytes:
    """Rebuild the picture from a sound made by `picture_to_sound`, edited or not, as PNG."""
    from PIL import Image

    pixels = _pixels(sound)
    out = io.BytesIO()
    Image.fromarray(pixels[..., 0] if pixels.shape[2] == 1 else pixels).save(out, "PNG")
    return out.getvalue()


def other_orders(file: bytes):
    """Yield the lowest bytes of a picture as in its sound, or of such a sound as in its picture."""
    if is_direct(file):
        pixels = _pixels(file)
        yield pixels[..., :-1 if pixels.shape[2] in (2, 4) else None].ravel()
    elif photo_suffix(file) == ".png":
        pixels = _read(file)
        for mono in (False, True):
            yield _samples(pixels, mono)


def _samples(pixels, mono):
    height, width, colours = pixels.shape
    channels = 1 if mono else 2
    order = _order(width, height, colours, mono)
    samples = np.full(-(-order.size // channels) * channels, SILENCE, np.uint8)
    samples[: order.size] = pixels.ravel()[order]
    return samples


def _pixels(sound):
    size = _size(sound)
    if size is None:
        raise Ds2pError("this sound was not made directly from a picture")
    width, height, colours, layout = size
    sound = sounds.to_wav(sound)
    info = wav.parse(sound)
    if info.channels != (1 if layout == b"mono" else 2):
        raise Ds2pError(f"to become a picture again, this sound must be {layout.decode()}")
    count = width * height * colours
    values = _values(sound, info)
    # Also keeps a forged size from filling the memory.
    if count == 0 or len(values) < count / 2:
        raise Ds2pError("more than half of the picture is missing in this sound")
    values = values[:count]
    pixels = np.full(count, SILENCE, np.uint8)
    pixels[_order(width, height, colours, layout == b"mono")[: len(values)]] = values
    return pixels.reshape(height, width, colours)


def _size(sound):
    """Return (width, height, colours, layout) from the comment, or None."""
    if flac_format.is_flac(sound):
        texts = [body for kind, body in flac_format.split(sound)[0] if kind == VORBIS_COMMENT]
    elif wav.is_wav(sound):
        texts = [sound[a:b] for name, a, b in wav.chunks(sound) if name in COMMENTS]
    else:
        return None
    match = next(filter(None, map(SIZE.search, texts)), None)
    return match and (int(match[1]), int(match[2]), int(match[3]), match[4])


def _order(width, height, colours, mono):
    """Return for every sample which value of the picture (row by row) it holds."""
    places = np.arange(width * height * colours, dtype=np.int32 if width * height < 1 << 29 else np.int64)
    planes = places.reshape(height, width, colours).transpose(2, 0, 1)
    if mono:
        return planes.ravel()
    half = width // 2
    halves = np.stack([planes[:, :, :half].ravel(), planes[:, :, width - half :].ravel()], axis=1)
    return np.concatenate([halves.ravel(), planes[:, :, half].ravel()]) if width % 2 else halves.ravel()


def _values(sound, info):
    """Return the samples of a WAV as pixel values. Editors may have changed their type."""
    data = sound[info.start : info.end]
    if info.kind == "uint":
        return np.frombuffer(data, np.uint8)
    if info.kind == "float":
        samples = np.nan_to_num(np.frombuffer(data, f"<f{info.sample_bytes}"))
        scaled = np.floor(samples.clip(-1, 1).astype(np.float64) * 128 + 0.5)
    else:
        shift = 8 * info.sample_bytes - 8
        samples = sounds.integers(data, info.sample_bytes).ravel().astype(np.int64)
        scaled = (samples + (1 << shift >> 1)) >> shift
    return (scaled + SILENCE).clip(0, 255).astype(np.uint8)


def _read(picture):
    """Return the pixels, upright, with shape (height, width, colours)."""
    from PIL import Image, ImageCms, ImageOps

    try:
        with Image.open(io.BytesIO(picture)) as image:
            profile = image.info.get("icc_profile")
            kind = image.format
            image = ImageOps.exif_transpose(image)
            if image.mode.startswith("I"):  # 16-bit grey
                image = Image.fromarray((np.asarray(image) >> 8).clip(0, 255).astype(np.uint8))
            elif image.mode == "1":
                image = image.convert("L")
            elif image.mode not in ("L", "LA", "RGB", "RGBA"):
                image = image.convert("RGBA" if image.has_transparency_data else "RGB")
            if profile and kind != "PNG" and image.mode == "RGB":
                # The profile gets lost. The pixels of a PNG stay as they are, though,
                # because they can hold hidden data.
                try:
                    image = ImageCms.profileToProfile(
                        image, ImageCms.ImageCmsProfile(io.BytesIO(profile)), ImageCms.createProfile("sRGB")
                    )
                except (ImageCms.PyCMSError, OSError):
                    pass  # damaged, or not for these colours
            pixels = np.asarray(image)
    except (OSError, SyntaxError, ValueError, Image.DecompressionBombError) as e:
        raise Ds2pError(f"cannot read this picture: {e}") from e
    return pixels.reshape(*pixels.shape[:2], -1)
