"""Create the files in core/src/test/resources with the Python version of ds2p.

The Kotlin engine must read them. Run from the repository root, with the test
dependencies installed: python android/make_fixtures.py
"""

import io
import sys
from itertools import islice
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
sys.path[:0] = [str(ROOT), str(ROOT / "tests")]

import test_ds2p as sounds  # noqa: E402
import test_sounds as formats  # noqa: E402
import test_pictures as pictures  # noqa: E402
import test_steg as covers  # noqa: E402

import ds2p  # noqa: E402

OUT = ROOT / "android/core/src/test/resources"
OUT.mkdir(parents=True, exist_ok=True)


def save(name, data):
    (OUT / name).write_bytes(data)


for name, wav in {
    "pcm8": sounds.make_wav(sounds.tone(3000, 1, 1), width=1),
    "pcm16": sounds.make_wav(sounds.tone(3000, 2), channels=2, tail=b"LIST\4\0\0\0abcd"),
    "pcm24": sounds.make_wav(sounds.tone(3000, 2, 3), channels=2, width=3),
    "pcm32": sounds.make_wav(sounds.noise(12000), width=4),
    "float32": sounds.make_wav((np.sin(np.arange(3000) / 20) / 3).astype("<f4").tobytes(), 3, 1, 4),
    "float64": sounds.make_wav(sounds.noise(16000), 3, 1, 8),
}.items():
    save(f"{name}.wav", wav)
    save(f"{name}.dng", ds2p.encode(wav))
for old in (ROOT / "tests/data").glob("v1_*.dng"):
    save(old.name, old.read_bytes())
    save(old.with_suffix(".wav").name, ds2p.decode(old.read_bytes()))

y, x = np.mgrid[:128, :160]
grain = np.random.default_rng(6).normal(0, 20, x.shape)
pixels = (9000 + 5000 * np.sin(x / 40) * np.cos(y / 60) + grain).astype(np.uint16)
photos = {
    "photo_plain": sounds.make_photo(pixels),
    "photo_jpeg": sounds.make_photo(pixels, "jpeg"),
    "photo_odd": sounds.make_photo(pixels[:101, :133], "jpeg"),
    "photo_colour": sounds.make_photo(np.stack([pixels, pixels // 2, pixels // 3], axis=2), "jpeg"),
}
for name, photo in photos.items():
    save(f"{name}.dng", photo)
    save(f"{name}.stereo.wav", ds2p.sonify(photo, keep_photo=False))
    save(f"{name}.mono.wav", ds2p.sonify(photo, 22050, keep_photo=False, mono=True))
save("photo_jpeg.full.wav", ds2p.sonify(photos["photo_jpeg"]))
save("photo_plain.full.flac", ds2p.sonify(photos["photo_plain"], flac=True))

png = covers.picture(size=(120, 90), mode="RGBA")
tone = sounds.make_wav(sounds.tone(1500))
save("secret.wav", tone)
save("hidden1.png", ds2p.hide(png, b"text \xc3\xb3", bits=1).data)
save("hidden2.png", ds2p.hide(covers.picture(size=(150, 100)), tone, "secret.wav", 2).data)
save("hidden3.dng", ds2p.hide(photos["photo_jpeg"], tone, "secret.wav", 3).data)
save("hidden_layers.png", ds2p.hide_all(covers.picture(size=(150, 100)), [
    ds2p.Item(b"first", bits=(2,)), ds2p.Item(tone, "secret.wav", (1, 3)),
])[0].data)
save("hidden_password.wav",
     ds2p.hide(sounds.make_wav(sounds.tone(9000)), tone, "secret.wav", password="zażółć").data)

for name, aiff in formats.AIFFS.items():
    save(f"aiff_{name}.aiff", aiff)
    save(f"aiff_{name}.wav", ds2p.sounds.to_wav(aiff))
for subtype, channels in (("PCM_S8", 1), ("PCM_16", 2), ("PCM_24", 2), ("PCM_16", 6)):
    flac = formats.make_flac(subtype, channels)
    save(f"flac_{subtype}_{channels}.flac", flac)
    save(f"flac_{subtype}_{channels}.wav", ds2p.sounds.to_wav(flac))
save("flac_picture.dng", ds2p.encode(formats.make_flac()))
save("hidden_flac.flac", ds2p.hide(formats.make_flac(), tone, "secret.wav").data)
save("hidden_aiff.aiff", ds2p.hide(formats.make_aiff(sounds.noise(60000), 2, 16), tone, "secret.wav", 2).data)

for name, size, speed in (("fast", 700, ds2p.air.FAST), ("robust", 200, ds2p.air.ROBUST)):
    sender = ds2p.AirSender(tone[:size], f"zdjęcie-{name}.bin", speed)
    pieces = list(islice(sender, sender.packets + 1))[1:]  # the first is lost
    save(f"air_{name}.wav", ds2p.sounds.build(b"".join(p.tobytes() for p in pieces), "int", 1, ds2p.air.RATE, 2))

ASSETS = ROOT / "android/app/src/androidTest/assets"
ASSETS.mkdir(parents=True, exist_ok=True)
for channels in ("mono", "stereo"):
    (ASSETS / f"{channels}.mp3").write_bytes(formats.make_compressed("mp3", "libmp3lame", channels))
    (ASSETS / f"{channels}.m4a").write_bytes(formats.make_compressed("ipod", "aac", channels))

for name in ("rgb", "alpha", "grey", "palette", "jpeg"):
    file = pictures.PICTURES[name]
    save(f"picture_{name}{ds2p.photo.photo_suffix(file)}", file)
    save(f"picture_{name}.wav", ds2p.sonify(file, keep_photo=False))

for name, mono in (("rgb", False), ("alpha", True), ("grey", False)):
    save(f"direct_{name}.wav", ds2p.picture_to_sound(pictures.PICTURES[name], mono=mono))
save("direct_rgb.flac", ds2p.picture_to_sound(pictures.PICTURES["rgb"], flac=True))
