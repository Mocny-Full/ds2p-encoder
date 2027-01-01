"""Check with the Python version what the Kotlin tests wrote to core/build/interop.

Run from the repository root after `gradle -p android -PcoreOnly :core:test`.
"""

import io
import sys
from pathlib import Path

import numpy as np
import rawpy
import soundfile
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

import ds2p  # noqa: E402
from ds2p import dng  # noqa: E402

RESOURCES = ROOT / "android/core/src/test/resources"
MADE = ROOT / "android/core/build/interop"


def original(name):
    return (RESOURCES / name).read_bytes()


def made(name):
    return (MADE / name).read_bytes()


def raw_pixels(data):
    with rawpy.imread(io.BytesIO(data)) as raw:
        return raw.raw_image_visible.astype(int)


def pixels(picture):
    return np.array(Image.open(io.BytesIO(picture)))


checked = 0
for path in sorted(MADE.glob("*")):
    kind, _, name = path.name.partition("-")
    data = path.read_bytes()
    if kind.startswith("expected_"):
        continue
    if kind == "layer":
        bits = tuple(map(int, name.partition("-")[2]))
        assert ds2p.reveal(data, bits=bits).data == made(f"expected_{path.name}"), path
    elif kind == "air":
        info = ds2p.wav.parse(data)
        sound = np.frombuffer(data[info.start : info.end], "<i2")
        files = ds2p.AirReceiver().add(np.append(sound, np.zeros(ds2p.air.RATE)))
        assert files == [("zdjęcie.wav", original("secret.wav"))], path
    elif kind == "encode":
        assert ds2p.decode(data) == original(Path(name).with_suffix(".wav")), path
        assert np.array_equal(raw_pixels(data), dng.read(data)[0]), path
    elif kind == "flac":  # the same sound as the WAV of that name
        samples, rate, bits = ds2p.flac.read(data)
        expected = ds2p.flac.read(original(name))
        assert np.array_equal(samples, expected[0]) and (rate, bits) == expected[1:], path
        tags = [soundfile.SoundFile(io.BytesIO(f)).copy_metadata() for f in (data, original(name))]
        assert tags[0] == tags[1] and tags[0]["title"], path
    elif kind == "sound":
        restored, suffix = ds2p.restore_sound(data)
        assert suffix == ".aiff" and restored == original(Path(name).with_suffix(".aiff")), path
    elif kind == "sonify":
        photo = ds2p.restore_photo(data)
        assert photo == original(Path(name).with_suffix(ds2p.photo.photo_suffix(photo))), path
    elif kind == "direct":
        picture = original("picture_" + name.partition(".")[0] + ".png")
        assert np.array_equal(pixels(ds2p.sound_to_picture(data)), pixels(picture)), path
    elif kind == "rebuilt":  # hidden in the sound by Kotlin
        assert ds2p.reveal(data).data == b"meet at noon", path
    elif kind == "hide":
        secret = ds2p.reveal(data, "zażółć")
        assert secret == (original("secret.wav"), "secret.wav"), path
        if name.startswith("photo"):
            change = np.abs(raw_pixels(data) - raw_pixels(original(name))).max()
            assert 0 < change <= 7, path
    else:
        raise SystemExit(f"unexpected file {path}")
    checked += 1
assert checked >= 30, "run the Kotlin tests first"
print(f"{checked} files from the Kotlin version are fine")
