import io
import struct

import numpy as np
import pytest
import rawpy
import tifffile

from ds2p import ChecksumError, Ds2pError, decode, dng, encode, restore_photo, sonify
from ds2p.cli import main


def make_wav(data, tag=1, channels=1, width=2, rate=48000, tail=b"", size=None):
    fmt = struct.pack("<HHIIHH", tag, channels, rate, rate * channels * width,
                      channels * width, width * 8)
    body = b"WAVEfmt " + struct.pack("<I", 16) + fmt + b"data"
    body += struct.pack("<I", len(data) if size is None else size) + data + tail
    return b"RIFF" + struct.pack("<I", len(body)) + body


def noise(n):
    return np.random.default_rng(1).bytes(n)


# Random bytes also cover NaNs, infinities and extreme sample values.
@pytest.mark.parametrize("tag,width", [(1, 1), (1, 2), (1, 3), (1, 4), (3, 4), (3, 8)])
@pytest.mark.parametrize("channels", [1, 2, 6])
@pytest.mark.parametrize("frames", [0, 1, 5000, 30001])
def test_roundtrip(tag, width, channels, frames):
    original = make_wav(noise(frames * channels * width), tag, channels, width)
    assert decode(encode(original)) == original


@pytest.mark.parametrize("original", [
    make_wav(noise(2000), tail=b"LIST\4\0\0\0abcd"),
    make_wav(noise(2001)),  # incomplete last sample
    make_wav(noise(2000), size=0xFFFFFFFF),  # streamed, unknown length
])
def test_unusual_files_are_restored_exactly(original):
    assert decode(encode(original)) == original


def test_samples_map_directly_to_pixels():
    data = np.array([[-32768, 1], [0, 2], [32767, 3]], "<i2")
    pixels, _ = dng.read(encode(make_wav(data.tobytes(), channels=2), width=64))
    rows = pixels.shape[0] // 2
    assert pixels[0, :4].tolist() == [0, 32768, 65535, 32768]
    assert pixels[rows, :3].tolist() == [32769, 32770, 32771]


def test_float_brightness_follows_waveform():
    data = np.array([-1, -0.5, 0, 0.5, 1], "<f4")
    pixels, _ = dng.read(encode(make_wav(data.tobytes(), tag=3, width=4)))
    row = pixels[0, :5].astype(int)
    assert (np.diff(row) > 0).all() and row[2] == 32768


def test_edited_picture():
    picture = bytearray(encode(make_wav(noise(200_000))))
    picture[-150_000] ^= 1
    with pytest.raises(ChecksumError):
        decode(bytes(picture))
    assert len(decode(bytes(picture), verify=False)) == 200_044


@pytest.mark.parametrize("bad", [b"", b"hello", make_wav(b"", tag=2), make_wav(b"")[:30]])
def test_encode_rejects(bad):
    with pytest.raises(Ds2pError):
        encode(bad)


def test_decode_rejects_damaged_files():
    picture = encode(make_wav(noise(2000)))
    for cut in [*range(0, 1200, 7), len(picture) - 1]:
        with pytest.raises(Ds2pError):
            decode(picture[:cut])


def test_cli(tmp_path, capsys):
    source, picture = tmp_path / "a.wav", tmp_path / "a.dng"
    source.write_bytes(make_wav(noise(2000)))
    assert main(["encode", str(source)]) == 0
    assert main(["encode", str(source)]) == 1
    assert "already exists" in capsys.readouterr().err
    assert main(["decode", str(picture), str(tmp_path / "b.wav")]) == 0
    assert (tmp_path / "b.wav").read_bytes() == source.read_bytes()


@pytest.mark.parametrize("frames", [1, 100_000])
def test_opens_in_libraw(frames):
    picture = encode(make_wav(noise(frames * 4), channels=2))
    with rawpy.imread(io.BytesIO(picture)) as raw:
        assert np.array_equal(raw.raw_image, dng.read(picture)[0])
        assert raw.postprocess().shape[:2] == raw.raw_image.shape


def make_photo(pixels, compression=None):
    """A camera-style DNG: Bayer mosaic (2-D pixels) or linear colour (3-D)."""
    tags = [
        (50706, 1, 4, b"\1\4\0\0", True),
        (50708, 2, 0, "Test Camera", True),
        (50721, 10, 9, (1, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 0, 1, 0, 1, 1, 1), True),
        (50728, 5, 3, (1, 1, 1, 1, 1, 1), True),
        (50717, 4, 1, 65535, True),
    ]
    if pixels.ndim == 2:
        photometric = "cfa"
        tags += [(33421, 3, 2, (2, 2), True), (33422, 1, 4, b"\0\1\1\2", True)]
    else:
        photometric = "linear_raw"
    out = io.BytesIO()
    tifffile.imwrite(out, pixels, photometric=photometric, compression=compression,
                     compressionargs={"lossless": True} if compression else None,
                     tile=(128, 128), extratags=tags, metadata=None,
                     **({"planarconfig": "contig"} if pixels.ndim == 3 else {}))
    return out.getvalue()


def samples_of(wav):
    assert wav[:4] == b"RIFF" and struct.unpack_from("<I", wav, 4)[0] == len(wav) - 8
    assert wav[36:40] == b"data"
    size = struct.unpack_from("<I", wav, 40)[0]
    return np.frombuffer(wav[44 : 44 + size], "<i2").astype(int)


def expected_sound(pixels):
    centred = pixels.astype(float).ravel() - pixels.mean()
    return centred * 32767 / np.abs(centred).max()


@pytest.mark.parametrize("compression", [None, "jpeg"])
def test_sonify_sensor_photo(compression):
    pixels = np.random.default_rng(2).integers(500, 60000, (256, 384), np.uint16)
    wav = sonify(make_photo(pixels, compression), rate=22050)
    assert struct.unpack_from("<I", wav, 24)[0] == 22050
    assert np.abs(samples_of(wav) - expected_sound(pixels)).max() <= 1


def test_sonify_colour_photo():
    pixels = np.random.default_rng(3).integers(0, 65535, (256, 384, 3), np.uint16)
    wav = sonify(make_photo(pixels))
    assert np.abs(samples_of(wav) - expected_sound(pixels.mean(axis=2))).max() <= 1


def test_sonify_flat_photo_is_silent():
    assert not samples_of(sonify(make_photo(np.full((256, 384), 900, np.uint16)))).any()


def test_sonify_rejects_bad_input():
    with pytest.raises(Ds2pError):
        sonify(b"not a photo")
    with pytest.raises(Ds2pError):
        sonify(make_photo(np.zeros((256, 384), np.uint16)), rate=0)


def test_sonify_cli(tmp_path, capsys):
    photo = tmp_path / "p.dng"
    pixels = np.arange(256 * 384).astype(np.uint16).reshape(256, 384)
    photo.write_bytes(make_photo(pixels))
    assert main(["decode", str(photo)]) == 1
    assert "sonify" in capsys.readouterr().err
    assert main(["sonify", str(photo)]) == 0
    assert main(["decode", str(tmp_path / "p.wav")]) == 1  # keeps the existing photo
    copy = (tmp_path / "p.wav").rename(tmp_path / "copy.wav")
    assert main(["decode", str(copy)]) == 0
    assert (tmp_path / "copy.dng").read_bytes() == photo.read_bytes()

    assert main(["sonify", "--sound-only", str(photo)]) == 0
    assert (tmp_path / "p.wav").stat().st_size == 44 + 2 * 256 * 384
    assert main(["decode", "-f", str(tmp_path / "p.wav")]) == 1
    assert "no photo" in capsys.readouterr().err


@pytest.mark.parametrize("extra", [b"", b"x"])  # even and odd file sizes
def test_photo_roundtrip(extra):
    pixels = np.random.default_rng(4).integers(0, 65535, (256, 384), np.uint16)
    photo = make_photo(pixels) + extra
    wav = sonify(photo)
    assert len(wav) % 2 == 0
    assert restore_photo(wav) == photo
    assert restore_photo(decode(encode(wav))) == photo


def test_damaged_photo_is_reported():
    photo = make_photo(np.zeros((256, 384), np.uint16))
    wav = bytearray(sonify(photo))
    wav[-1000] ^= 1
    with pytest.raises(ChecksumError):
        restore_photo(bytes(wav))
    assert len(restore_photo(bytes(wav), verify=False)) == len(photo)
    with pytest.raises(Ds2pError):
        restore_photo(bytes(wav[:-5000]))
