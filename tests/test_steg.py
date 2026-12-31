import io
import unicodedata

import numpy as np
import pytest
import rawpy
import soundfile
import tifffile
from PIL import Image
from test_ds2p import make_photo, make_wav, noise, smooth_photo, tone

from ds2p import (
    ChecksumError, Ds2pError, PasswordError, decode, encode, hide, restore_photo, reveal, sonify, space,
)
from ds2p import crypt
from ds2p.cli import main
from ds2p.covers import open_cover
from ds2p.steg import HEADER_SAMPLES


def picture(kind="PNG", mode="RGB", size=(300, 200), **options):
    channels = len(Image.new(mode, (1, 1)).getbands())
    pixels = np.frombuffer(noise(size[0] * size[1] * channels), np.uint8)
    out = io.BytesIO()
    Image.fromarray(pixels.reshape(size[1], size[0], channels).squeeze()).save(out, kind, **options)
    return out.getvalue()


def flac_file(subtype="PCM_16"):
    out = io.BytesIO()
    x = np.sin(np.arange(60_000) * 0.02).reshape(-1, 2) * 0.3
    soundfile.write(out, x, 44100, format="FLAC", subtype=subtype)
    return out.getvalue()


COVERS = {
    "wav8": make_wav(tone(50_000, width=1), width=1),
    "wav16": make_wav(tone(50_000, 2), channels=2, tail=b"LIST\4\0\0\0abcd"),
    "wav24": make_wav(tone(50_000, 1, 3), width=3),
    "wav32": make_wav(noise(200_000), width=4),
    "float": make_wav(noise(200_000), tag=3, width=4),
    "flac16": flac_file(),
    "flac24": flac_file("PCM_24"),
    "ds2p dng": encode(make_wav(tone(50_000, 2), channels=2), 512),
    "raw dng": smooth_photo(),
    "png": picture(),
    "png grey": picture(mode="L"),
    "jpeg": picture("JPEG"),
}


@pytest.mark.parametrize("bits", [1, 2, 3])
@pytest.mark.parametrize("cover", COVERS.values(), ids=COVERS)
def test_full_space_is_usable(cover, bits):
    room = space(cover)[bits]
    secret = noise(room - 2 - len("x.bin"))
    result = hide(cover, secret, "x.bin", bits)
    assert (result.bits, result.used, result.space) == (bits, room, room)
    assert reveal(result.data) == (secret, "x.bin")
    with pytest.raises(Ds2pError, match="not enough space"):
        hide(cover, secret + b"x", "x.bin", bits)


def test_sound_changes_only_in_lowest_bits():
    cover = COVERS["wav16"]
    for bits in (1, 2, 3):
        changed = hide(cover, noise(5000), "x", bits).data
        a, b = (np.frombuffer(w[44:200_044], "<i2").astype(int) for w in (cover, changed))
        assert 0 < np.abs(a - b).max() < 2**bits
        assert changed[:44] == cover[:44] and changed[200_044:] == cover[200_044:]


@pytest.mark.parametrize("name", ["flac16", "flac24"])
def test_flac_changes_only_in_lowest_bits(name):
    changed = hide(COVERS[name], noise(5000), "x", 1).data
    shift = 16 if name == "flac16" else 8
    a, b = (soundfile.read(io.BytesIO(f), dtype="int32")[0].astype(int) >> shift
            for f in (COVERS[name], changed))
    assert np.abs(a - b).max() == 1


def test_smallest_mode_is_chosen():
    room = space(COVERS["png"])
    for bits in (1, 2, 3):
        assert hide(COVERS["png"], noise(room[bits] - 10), "x").bits == bits


@pytest.mark.parametrize("compression", [None, "jpeg"])
@pytest.mark.parametrize("shape", [(256, 384), (250, 390), (256, 384, 3)])
def test_camera_photo_as_cover(compression, shape):
    pixels = np.random.default_rng(1).integers(0, 65536, shape, np.uint16)
    photo = make_photo(pixels, compression)
    result = hide(photo, noise(9000), "x", 2)
    assert reveal(result.data).data == noise(9000)
    with rawpy.imread(io.BytesIO(photo)) as a, rawpy.imread(io.BytesIO(result.data)) as b:
        difference = a.raw_image_visible.astype(int) - b.raw_image_visible
    assert 0 < np.abs(difference).max() <= 3


def test_two_component_12_bit_photo_as_cover():
    """The layout that cameras and Adobe's converter use for sensor data."""
    import imagecodecs

    pixels = np.random.default_rng(2).integers(0, 4096, (256, 384), np.uint16)
    tiles = [
        imagecodecs.jpeg_encode(
            pixels[y : y + 128, x : x + 128].reshape(128, 64, 2).copy(),
            lossless=True, predictor=1, bitspersample=12)
        for y in range(0, 256, 128) for x in range(0, 384, 128)
    ]
    out = io.BytesIO()
    tifffile.imwrite(
        out, iter(tiles), shape=pixels.shape, dtype=np.uint16, photometric="cfa",
        compression="jpeg", tile=(128, 128), metadata=None,
        extratags=[(50706, 1, 4, b"\1\4\0\0", True), (50708, 2, 0, "Test", True),
                   (33421, 3, 2, (2, 2), True), (33422, 1, 4, b"\0\1\1\2", True),
                   (51111, 1, 16, b"0123456789abcdef", True)])
    photo = out.getvalue()
    result = hide(photo, noise(9000), "x", 1).data
    assert reveal(result).data == noise(9000)
    with rawpy.imread(io.BytesIO(result)) as raw:
        assert np.abs(raw.raw_image_visible.astype(int) - pixels).max() == 1
    before, after = (tifffile.TiffFile(io.BytesIO(f)).pages[0].tags for f in (photo, result))
    assert 51111 in before and 51111 not in after and len(after) == len(before) - 1


def test_picture_made_from_sound_still_decodes():
    sound = COVERS["wav16"]
    changed = hide(encode(sound), b"hi").data
    assert reveal(decode(changed)) == (b"hi", "")
    assert reveal(encode(hide(sound, b"hi").data)) == (b"hi", "")


@pytest.mark.parametrize("flac", [False, True])
def test_sound_made_from_photo_still_decodes(flac):
    photo = smooth_photo()
    changed = hide(sonify(photo, flac=flac), b"hi").data
    assert reveal(changed).data == b"hi" and restore_photo(changed) == photo


def test_hidden_sound_is_compressed():
    secret = make_wav(tone(20_000))
    result = hide(COVERS["png"], secret, "s.wav")
    assert result.used < 0.8 * len(secret)
    assert reveal(result.data) == (secret, "s.wav")


@pytest.mark.parametrize("mode", ["LA", "RGBA"])
def test_transparency_is_kept(mode):
    cover = picture(mode=mode)
    changed = hide(cover, noise(2000), "x", 3).data
    a, b = (np.array(Image.open(io.BytesIO(f))).astype(int) for f in (cover, changed))
    assert np.array_equal(a[..., -1], b[..., -1]) and np.abs(a - b).max() <= 7


def test_rotated_jpeg_cover_stays_upright():
    exif = Image.Exif()
    exif[0x0112] = 6
    changed = hide(picture("JPEG", exif=exif), b"hi").data
    with Image.open(io.BytesIO(changed)) as image:
        assert image.size == (200, 300) and not image.getexif().get(0x0112)


def test_changes_are_detected():
    cover = make_wav(tone(50_000))
    with pytest.raises(Ds2pError, match="nothing is hidden"):
        reveal(cover)
    changed = bytearray(hide(cover, noise(1000), "x").data)
    changed[44 + 2 * 3000] ^= 1
    with pytest.raises(ChecksumError):
        reveal(bytes(changed))


@pytest.mark.parametrize("bad", [b"", b"hello", make_wav(b""), make_wav(noise(200)),
                                 picture()[:500], smooth_photo()[:5000], flac_file()[:3000]])
def test_bad_covers(bad):
    with pytest.raises(Ds2pError):
        hide(bad, b"hi")


def test_cli(tmp_path, capsys):
    cover, secret = tmp_path / "c.png", tmp_path / "s.wav"
    cover.write_bytes(COVERS["png"])
    secret.write_bytes(make_wav(tone(5000)))
    assert main(["space", str(cover), str(secret)]) == 0
    text = capsys.readouterr().out
    assert "1-bit" in text and "2-bit" in text and "3-bit" in text and "fits" in text

    assert main(["hide", str(cover), str(secret)]) == 0
    assert main(["reveal", str(tmp_path / "c-hidden.png")]) == 1  # s.wav exists
    assert "already exists" in capsys.readouterr().err
    assert main(["reveal", str(tmp_path / "c-hidden.png"), str(tmp_path / "t.wav")]) == 0
    assert (tmp_path / "t.wav").read_bytes() == secret.read_bytes()

    assert main(["hide", str(cover), "--text", "zażółć \x1b[2J", "-o", str(tmp_path / "t.png")]) == 0
    capsys.readouterr()
    assert main(["reveal", str(tmp_path / "t.png")]) == 0
    assert capsys.readouterr().out == "zażółć \ufffd[2J\n"
    assert main(["hide", str(cover), "--text", "x", "-o", str(tmp_path / "t.jpg")]) == 1
    assert main(["hide", str(cover)]) == 1


def test_hidden_name_cannot_leave_the_folder(tmp_path):
    folder = tmp_path / "in"
    folder.mkdir()
    (folder / "c.png").write_bytes(hide(COVERS["png"], b"x", "../../evil.txt").data)
    assert main(["reveal", str(folder / "c.png")]) == 0
    assert (folder / "evil.txt").read_bytes() == b"x"
    (folder / "d.png").write_bytes(hide(COVERS["png"], b"x", "..").data)
    assert main(["reveal", str(folder / "d.png")]) == 1


def test_password():
    secret = make_wav(tone(5000))
    result = hide(COVERS["png"], secret, "private-name.wav", password="zażółć")
    assert reveal(result.data, "zażółć") == (secret, "private-name.wav")
    assert reveal(result.data, unicodedata.normalize("NFD", "zażółć")).data == secret
    for wrong in (None, "zazolc"):
        with pytest.raises(PasswordError):
            reveal(result.data, wrong)
    with pytest.raises(Ds2pError, match="empty"):
        hide(COVERS["png"], secret, password="")


def test_encrypted_data_shows_nothing_about_the_secret():
    low = [open_cover(hide(COVERS["wav16"], b"attack at dawn", "plan.txt", 1, "pw").data).low
           for _ in range(2)]
    content = [np.packbits(x[HEADER_SAMPLES : HEADER_SAMPLES + 600] & 1).tobytes() for x in low]
    assert content[0] != content[1]  # fresh salt every time
    assert b"attack" not in content[0] and b"plan" not in content[0]


def test_password_space_is_exact():
    room = space(COVERS["png"])[1]
    secret = noise(room - 2 - 1 - 1 - crypt.OVERHEAD)
    assert hide(COVERS["png"], secret, "x", 1, "pw").used == room
    with pytest.raises(Ds2pError, match="not enough space"):
        hide(COVERS["png"], secret + b"x", "x", 1, "pw")


def test_password_cli(tmp_path, capsys, monkeypatch):
    cover, out, file = tmp_path / "c.png", tmp_path / "o.png", tmp_path / "pw.txt"
    cover.write_bytes(COVERS["png"])
    file.write_text("hunter2\n")
    hiding = ["hide", "-f", str(cover), "--text", "hi", "-o", str(out)]

    def typed(*answers):
        answers = iter(answers)
        monkeypatch.setattr("getpass.getpass", lambda prompt: next(answers))

    typed("one", "two")
    assert main([*hiding, "--password"]) == 1 and not out.exists()
    typed("hunter2", "hunter2")
    assert main([*hiding, "--password"]) == 0
    assert "encrypted" in capsys.readouterr().out
    assert main(["reveal", str(out), "--password-file", str(file)]) == 0
    assert capsys.readouterr().out == "hi\n"
    monkeypatch.setattr("sys.stdin.isatty", lambda: False, raising=False)
    assert main(["reveal", str(out)]) == 1
    assert "password" in capsys.readouterr().err
    monkeypatch.setattr("sys.stdin.isatty", lambda: True, raising=False)
    typed("hunter2")
    assert main(["reveal", str(out)]) == 0
    typed("wrong")
    assert main(["reveal", str(out), "--password"]) == 1
    file.write_text("")
    assert main([*hiding, "--password-file", str(file)]) == 1
