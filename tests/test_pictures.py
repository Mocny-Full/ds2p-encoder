import io

import numpy as np
import pytest
from PIL import Image
from test_ds2p import make_photo

from ds2p import Ds2pError, hide, restore_photo, reveal, sonify, wav
from ds2p.cli import main

RNG = np.random.default_rng(7)
COLOURS = RNG.integers(0, 256, (40, 61, 3), np.uint8)


def save(pixels, form="PNG", **options):
    out = io.BytesIO()
    image = pixels if isinstance(pixels, Image.Image) else Image.fromarray(pixels)
    image.save(out, form, **options)
    return out.getvalue()


def samples(sound):
    info = wav.parse(sound)
    return np.frombuffer(sound[info.start : info.end], "<i2").reshape(-1, info.channels)


PICTURES = {
    "rgb": save(COLOURS),
    "alpha": save(np.dstack([COLOURS, COLOURS[..., 0]])),
    "grey": save(COLOURS[..., 0]),
    "grey16": save(COLOURS[..., 0].astype(np.uint16) * 257),
    "palette": save(Image.fromarray(COLOURS).quantize(16)),
    "bilevel": save(Image.fromarray(COLOURS).convert("1")),
    "jpeg": save(COLOURS, "JPEG"),
    "cmyk": save(Image.fromarray(COLOURS).convert("CMYK"), "JPEG"),
    "mpo": save(COLOURS, "MPO", save_all=True, append_images=[Image.fromarray(COLOURS)]),
}


@pytest.mark.parametrize("picture", PICTURES.values(), ids=PICTURES)
@pytest.mark.parametrize("flac", [False, True])
def test_pictures_are_restored(picture, flac):
    assert restore_photo(sonify(picture, flac=flac)) == picture


def test_sound_follows_brightness():
    for name in ("rgb", "alpha"):
        x = samples(sonify(PICTURES[name], mono=True))[:, 0]
        assert np.corrcoef(x, COLOURS.mean(axis=2).ravel())[0, 1] > 0.99999
        assert np.abs(x).max() == 32767
    # The same as a raw photo with these pixels.
    grey = RNG.integers(0, 256, (256, 384), np.uint8)
    raw = make_photo(grey.astype(np.uint16))
    assert np.array_equal(samples(sonify(save(grey))), samples(sonify(raw)))


def test_turned_photos_are_upright():
    smooth = np.add.outer(np.arange(80) * 2, np.arange(48)).astype(np.uint8)
    exif = Image.Exif()
    exif[0x0112] = 6  # turn clockwise
    turned = save(smooth, "JPEG", exif=exif, quality=100)
    x = samples(sonify(turned, mono=True))[:, 0]
    assert np.corrcoef(x, np.rot90(smooth, -1).ravel())[0, 1] > 0.999


def test_hides_in_photos_with_extra_pictures():
    result = hide(PICTURES["mpo"], b"hi")
    assert result.suffix == ".png" and reveal(result.data).data == b"hi"


def test_damaged_pictures():
    for name in ("rgb", "jpeg"):
        for size in (10, 200):
            with pytest.raises(Ds2pError):
                sonify(PICTURES[name][:size])


@pytest.mark.parametrize("name,suffix", [("rgb", ".png"), ("jpeg", ".jpg")])
def test_cli(tmp_path, name, suffix):
    source = tmp_path / f"a{suffix}"
    source.write_bytes(PICTURES[name])
    assert main(["sonify", str(source)]) == 0
    source.unlink()
    assert main(["decode", str(tmp_path / "a.wav")]) == 0
    assert source.read_bytes() == PICTURES[name]
