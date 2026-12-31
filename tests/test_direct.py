import io
import struct

import numpy as np
import pytest
import soundfile
from PIL import Image, ImageCms
from test_pictures import COLOURS, PICTURES, save

from ds2p import (
    Ds2pError, decode, encode, hide, picture_to_sound, restore_sound, reveal, sound_to_picture, sounds, wav,
)
from ds2p.cli import main
from ds2p.direct import is_direct


def pixels(picture):
    return np.array(Image.open(io.BytesIO(picture)))


GREY_ALPHA = Image.fromarray(np.dstack([COLOURS[..., 0], COLOURS[..., 1]]), "LA")
EXACT = {
    "rgb": save(COLOURS),
    "even": save(COLOURS[:39, :60]),
    "alpha": PICTURES["alpha"],
    "grey": PICTURES["grey"],
    "grey alpha": save(GREY_ALPHA),
    "column": save(COLOURS[:, :1]),
    "pixel": save(COLOURS[:1, :1]),
}


@pytest.mark.parametrize("mono", [False, True])
@pytest.mark.parametrize("flac", [False, True])
@pytest.mark.parametrize("picture", EXACT.values(), ids=EXACT)
def test_pixels_are_rebuilt_exactly(picture, flac, mono):
    sound = picture_to_sound(picture, flac=flac, mono=mono)
    assert is_direct(sound)
    assert picture not in sound
    assert np.array_equal(pixels(sound_to_picture(sound)), pixels(picture))
    # Also by way of a picture of the sound.
    if len(COLOURS) == len(pixels(picture)):
        again = restore_sound(encode(sound))[0]
        assert np.array_equal(pixels(sound_to_picture(again)), pixels(picture))


@pytest.mark.parametrize("name", ["jpeg", "mpo", "cmyk", "palette", "bilevel", "grey16"])
def test_other_pictures(name):
    result = pixels(sound_to_picture(picture_to_sound(PICTURES[name])))
    image = Image.open(io.BytesIO(PICTURES[name]))
    if name == "grey16":
        expected = COLOURS[..., 0]
    else:
        expected = np.array(image.convert("L" if name == "bilevel" else "RGB"))
    assert np.array_equal(result, expected)


def test_layout():
    sound = picture_to_sound(EXACT["even"])
    info = wav.parse(sound)
    samples = np.frombuffer(sound[info.start : info.end], np.uint8).reshape(-1, 2)
    assert samples.shape == (39 * 30 * 3, 2)
    assert np.array_equal(samples[: 39 * 30, 0], COLOURS[:39, :30, 0].ravel())
    assert np.array_equal(samples[-39 * 30 :, 1], COLOURS[:39, 30:60, 2].ravel())


@pytest.mark.parametrize("subtype", ["PCM_U8", "PCM_16", "PCM_24", "PCM_32", "FLOAT", "DOUBLE"])
def test_sound_editors_may_change_the_type(subtype):
    with soundfile.SoundFile(io.BytesIO(picture_to_sound(EXACT["rgb"]))) as f:
        x, comment = f.read(), f.comment
    assert comment.startswith("ds2p-picture")
    out = io.BytesIO()
    with soundfile.SoundFile(out, "w", 48000, 2, subtype, format="WAV") as f:
        f.comment = comment
        f.write(x)
    assert np.array_equal(pixels(sound_to_picture(out.getvalue())), COLOURS)


def test_changes_to_the_sound_change_the_picture():
    sound = bytearray(picture_to_sound(EXACT["even"], mono=True))
    start = wav.parse(bytes(sound)).start
    sound[start : start + 60 * 10] = bytes(600)  # the first 10 rows of red
    result = pixels(sound_to_picture(bytes(sound)))
    assert not result[:10, :, 0].any()
    assert np.array_equal(result[10:], COLOURS[10:39, :60])
    assert np.array_equal(result[..., 1:], COLOURS[:39, :60, 1:])


def shortened(sound, keep, channels=2):
    info = wav.parse(sound)
    end = info.start + int((info.end - info.start) * keep) // 2 * 2
    comment = next(sound[a:b] for name, a, b in wav.chunks(sound) if name == b"LIST")
    return sounds.build(sound[info.start : end], "uint", channels, 48000, 1, (b"LIST", comment))


def test_shorter_sounds():
    sound = picture_to_sound(EXACT["even"])
    result = pixels(sound_to_picture(shortened(sound, 0.8)))
    assert np.array_equal(result[..., 0], COLOURS[:39, :60, 0])
    assert (result[-1, :, 2] == 128).all()
    with pytest.raises(Ds2pError, match="missing"):
        sound_to_picture(shortened(sound, 0.4))


def test_rejects():
    sound = picture_to_sound(EXACT["rgb"])
    mixed = shortened(sound, 1, channels=1)
    size = b"ds2p-picture 1 99999x99999x4 stereo\0"
    comment = b"INFOICMT" + struct.pack("<I", len(size)) + size
    forged = sounds.build(bytes(1000), "uint", 2, 48000, 1, (b"LIST", comment))
    assert is_direct(forged) and is_direct(mixed)
    for bad in (sound.replace(b"ds2p-picture", b"ds2p-other  "), forged, mixed, b"", PICTURES["rgb"]):
        with pytest.raises(Ds2pError):
            sound_to_picture(bad)
    with pytest.raises(Ds2pError, match="only JPEG and PNG"):
        picture_to_sound(encode(sound))
    with pytest.raises(Ds2pError):
        picture_to_sound(PICTURES["jpeg"][:300])
    with pytest.raises(Ds2pError, match="sample rate"):
        picture_to_sound(PICTURES["rgb"], rate=0)


@pytest.mark.parametrize("flac", [False, True])
@pytest.mark.parametrize("mono", [False, True])
@pytest.mark.parametrize("bits", [1, 2, 3])
@pytest.mark.parametrize("name", ["rgb", "alpha", "even"])
def test_hidden_data_survives_both_ways(name, bits, mono, flac):
    secret = b"x" * 150 + bytes(range(150))
    hidden = hide(picture_to_sound(EXACT[name], flac=flac, mono=mono), secret, "a.bin", bits)
    picture = sound_to_picture(hidden.data)
    assert reveal(picture) == (secret, "a.bin")
    assert np.abs(pixels(picture).astype(int) - pixels(EXACT[name])).max() <= 7
    # Hidden in the picture, revealed from its sound.
    picture = hide(EXACT[name], secret, "a.bin", bits).data
    assert reveal(picture_to_sound(picture, flac=flac, mono=mono)) == (secret, "a.bin")


def test_colour_profiles_of_jpegs():
    profile = ImageCms.ImageCmsProfile(ImageCms.createProfile("sRGB")).tobytes()
    smooth = np.full((16, 16, 3), (200, 100, 50), np.uint8)
    for content in (profile, b"damaged"):
        sound = picture_to_sound(save(smooth, "JPEG", icc_profile=content))
        assert np.abs(pixels(sound_to_picture(sound)).astype(int) - smooth).max() <= 3


def test_cli(tmp_path):
    source = tmp_path / "a.jpg"
    source.write_bytes(PICTURES["jpeg"])
    for output in ("a.wav", "b.flac"):
        sound = tmp_path / output
        assert main(["sonify", "--direct", str(source), str(sound)]) == 0
        assert main(["decode", str(sound)]) == 0
        assert np.array_equal(pixels(sound.with_suffix(".png").read_bytes()), pixels(PICTURES["jpeg"]))
    with pytest.raises(SystemExit):
        main(["sonify", "--direct", "--sound-only", str(source)])
    assert decode(encode(sounds.to_wav((tmp_path / "b.flac").read_bytes())))
