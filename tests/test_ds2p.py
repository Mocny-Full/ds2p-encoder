import io
import struct
from pathlib import Path

import numpy as np
import pytest
import rawpy
import soundfile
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
    picture = bytearray(encode(make_wav(noise(200_000))))  # noise: not compressed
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
    channels, rate, byte_rate, align = struct.unpack_from("<HIIH", wav, 22)
    assert (byte_rate, align) == (rate * channels * 2, channels * 2)
    return np.frombuffer(wav[44 : 44 + size], "<i2").astype(int).reshape(-1, channels)


def expected_sound(pixels):
    half = -(-pixels.shape[1] // 2)
    halves = pixels[:, :half], pixels[:, -half:]
    centred = np.stack([h.astype(float).ravel() - h.mean() for h in halves], axis=1)
    return centred * 32767 / np.abs(centred).max()


@pytest.mark.parametrize("compression", [None, "jpeg"])
@pytest.mark.parametrize("width", [384, 383])
def test_sonify_sensor_photo(compression, width):
    pixels = np.random.default_rng(2).integers(500, 60000, (256, width), np.uint16)
    wav = sonify(make_photo(pixels, compression), rate=22050)
    assert struct.unpack_from("<I", wav, 24)[0] == 22050
    assert np.abs(samples_of(wav) - expected_sound(pixels)).max() <= 1


def test_sonify_colour_photo():
    pixels = np.random.default_rng(3).integers(0, 65535, (256, 384, 3), np.uint16)
    wav = sonify(make_photo(pixels))
    assert np.abs(samples_of(wav) - expected_sound(pixels.mean(axis=2))).max() <= 1


def test_halves_of_photo_are_left_and_right():
    pixels = np.full((256, 384), 900, np.uint16)
    pixels[:, 192:] += np.random.default_rng(8).integers(0, 9000, (256, 192), np.uint16)
    left, right = samples_of(sonify(make_photo(pixels))).T
    assert not left.any() and np.abs(right).max() == 32767


@pytest.mark.parametrize("flac", [False, True])
def test_mono_plays_whole_rows(flac):
    pixels = np.random.default_rng(9).integers(500, 60000, (256, 383), np.uint16)
    photo = make_photo(pixels)
    sound = sonify(photo, mono=True, flac=flac)
    samples, _ = soundfile.read(io.BytesIO(sound), dtype="int16", always_2d=True)
    centred = pixels.ravel() - pixels.mean()
    assert samples.shape == (pixels.size, 1)
    assert np.abs(samples[:, 0] - centred * 32767 / np.abs(centred).max()).max() <= 1
    assert restore_photo(sound) == photo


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
    packed = bytearray(sonify(make_photo(np.zeros((256, 384), np.uint16))))
    packed[-100] ^= 1
    with pytest.raises(Ds2pError):
        restore_photo(bytes(packed))

    pixels = np.random.default_rng(7).integers(0, 65536, (256, 384), np.uint16)
    photo = make_photo(pixels) + noise(100_000)  # not compressible
    wav = bytearray(sonify(photo))
    wav[-1000] ^= 1
    with pytest.raises(ChecksumError):
        restore_photo(bytes(wav))
    assert len(restore_photo(bytes(wav), verify=False)) == len(photo)
    with pytest.raises(Ds2pError):
        restore_photo(bytes(wav[:-5000]))


def tone(frames, channels=1, width=2):
    """A quiet sine with noise; returns little-endian integer samples."""
    top = 1 << (8 * width - 1)
    t = np.arange(frames * channels) // channels
    x = np.sin(t * 0.02) * 0.2 + np.random.default_rng(5).normal(0, 1e-3, len(t))
    x = (x * top).astype("<i4")
    if width == 1:
        return (x + 128).astype(np.uint8).tobytes()
    return x.view(np.uint8).reshape(-1, 4)[:, :width].tobytes()


@pytest.mark.parametrize("width,limit", [(1, 0.6), (2, 0.65), (3, 0.85)])
@pytest.mark.parametrize("picture_width", [None, 1001, 4000])
def test_pictures_are_compressed(width, limit, picture_width):
    original = make_wav(tone(200_000, 2, width), channels=2, width=width)
    picture = encode(original, picture_width)
    assert len(picture) < limit * len(original)
    assert decode(picture) == original
    with rawpy.imread(io.BytesIO(picture)) as raw:
        assert np.array_equal(raw.raw_image_visible, dng.read(picture)[0])


def test_damaged_compressed_picture():
    picture = encode(make_wav(tone(200_000)))
    for at in range(30_000, len(picture), 9_001):
        damaged = bytearray(picture)
        damaged[at] ^= 0x55
        with pytest.raises(Ds2pError):
            decode(bytes(damaged))
    with pytest.raises(Ds2pError):
        decode(picture[:-1])


@pytest.mark.parametrize("width", [1, 3])
def test_version_1_pictures_still_decode(width):
    picture = Path(__file__).parent / "data" / f"v1_{width * 8}bit.dng"
    assert decode(picture.read_bytes()) == make_wav(noise(500 * width), width=width)


def smooth_photo():
    y, x = np.mgrid[:512, :512]
    grain = np.random.default_rng(6).normal(0, 20, x.shape)
    return make_photo((9000 + 5000 * np.sin(x / 40) * np.cos(y / 60) + grain).astype(np.uint16))


def test_flac_holds_same_sound_and_photo():
    photo = smooth_photo()
    wav, flac = sonify(photo), sonify(photo, flac=True)
    assert len(flac) < 0.8 * len(wav)
    sound, rate = soundfile.read(io.BytesIO(flac), dtype="int16")
    assert rate == 48000 and np.array_equal(sound, samples_of(wav))
    assert restore_photo(flac) == restore_photo(wav) == photo
    for cut in (6, 50, 5000):
        with pytest.raises(Ds2pError):
            restore_photo(flac[:cut])


def test_photo_larger_than_one_flac_block():
    photo = make_photo(np.zeros((256, 384), np.uint16)) + noise(1 << 25)
    assert restore_photo(sonify(photo, flac=True)) == photo


def test_uncompressed_photo_is_packed():
    photo = smooth_photo()
    assert len(sonify(photo)) - len(sonify(photo, keep_photo=False)) < 0.95 * len(photo)


def test_mono_cli(tmp_path):
    photo = tmp_path / "p.dng"
    photo.write_bytes(smooth_photo())
    for options, channels in ([], 2), (["--mono"], 1):
        assert main(["sonify", "-f", *options, str(photo)]) == 0
        assert soundfile.info(tmp_path / "p.wav").channels == channels


def test_flac_cli(tmp_path):
    photo = tmp_path / "p.dng"
    photo.write_bytes(smooth_photo())
    assert main(["sonify", "--flac", str(photo)]) == 0
    assert main(["sonify", str(photo), str(tmp_path / "q.flac")]) == 0
    assert (tmp_path / "p.flac").read_bytes() == (tmp_path / "q.flac").read_bytes()
    assert main(["decode", str(tmp_path / "q.flac")]) == 0
    assert (tmp_path / "q.dng").read_bytes() == photo.read_bytes()
