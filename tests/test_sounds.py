import io
import struct

import av
import numpy as np
import pytest
import soundfile
from test_ds2p import make_wav, noise, smooth_photo, tone

from ds2p import Ds2pError, decode, encode, flac, hide, restore_photo, restore_sound, reveal, sonify, sounds
from ds2p.cli import main


def make_aiff(data, channels, bits, form=None, rate=44100, tail=b""):
    width = (bits + 7) // 8
    mantissa = rate << (63 - rate.bit_length() + 1)
    common = struct.pack(">HIHHQ", channels, len(data) // width // channels, bits,
                         16383 + rate.bit_length() - 1, mantissa)
    if form:
        common += form + b"\0\0"
    body = (b"AIFC" if form else b"AIFF") + b"COMM" + struct.pack(">I", len(common)) + common
    body += b"SSND" + struct.pack(">III", len(data) + 8, 0, 0) + data + b"\0" * (len(data) & 1) + tail
    return b"FORM" + struct.pack(">I", len(body)) + body


def make_flac(subtype="PCM_16", channels=2, comment="a title"):
    out = io.BytesIO()
    x = np.sin(np.arange(20_000 * channels) * 0.02).reshape(-1, channels) * 0.3
    with soundfile.SoundFile(out, "w", 44100, channels, subtype, format="FLAC") as f:
        f.title = comment
        f.write(x)
    return out.getvalue()


def make_compressed(form, codec, channels="stereo", sample_format="fltp", rate=44100):
    """Encode a sine of one second; returns the file."""
    out = io.BytesIO()
    with av.open(out, "w", format=form) as file:
        stream = file.add_stream(codec, rate=rate, layout=channels)
        count = 1 if channels == "mono" else 2
        x = np.sin(np.arange(rate) * 2 * np.pi * 440 / rate) * 0.5
        if sample_format == "s32p":
            x = (np.rint(x * (1 << 23)).astype(np.int32) << 8)
        else:
            x = x.astype(np.float32)
        frame = av.AudioFrame.from_ndarray(np.stack([x] * count), sample_format, channels)
        frame.sample_rate = rate
        for packet in [*stream.encode(frame), *stream.encode(None)]:
            file.mux(packet)
    return out.getvalue()


AIFFS = {
    "8": make_aiff(noise(3001), 1, 8),
    "16": make_aiff(noise(8000), 2, 16, tail=b"NAME\0\0\0\4abcd"),
    "24": make_aiff(noise(9000), 1, 24),
    "32": make_aiff(noise(8000), 2, 32, rate=96000),
    "sowt": make_aiff(noise(8000), 2, 16, b"sowt"),
    "float": make_aiff(np.linspace(-1, 1, 2000).astype(">f4").tobytes(), 1, 32, b"fl32"),
    "truncated": make_aiff(noise(8000), 2, 16)[:-1001],
}


@pytest.mark.parametrize("original", AIFFS.values(), ids=AIFFS)
def test_aiff_is_restored_exactly(original):
    assert restore_sound(encode(original)) == (original, ".aiff")
    result = hide(original, b"hi", bits=2)
    assert result.suffix == ".aiff" and reveal(result.data).data == b"hi"
    # The secret survives becoming a picture and back.
    assert reveal(encode(result.data)).data == b"hi"


@pytest.mark.parametrize("subtype,width", [("PCM_16", 2), ("PCM_24", 3), ("FLOAT", 4)])
def test_aiff_sounds_the_same_as_wav(subtype, width):
    x = np.sin(np.arange(3000) * 0.05).reshape(-1, 2) * 0.7
    out = io.BytesIO()
    soundfile.write(out, x, 32000, format="AIFF", subtype=subtype)
    wav = sounds.to_wav(out.getvalue())
    a, b = (soundfile.read(io.BytesIO(f)) for f in (out.getvalue(), wav))
    assert np.array_equal(a[0], b[0]) and a[1] == b[1] == 32000


@pytest.mark.parametrize("subtype", ["PCM_S8", "PCM_16", "PCM_24"])
@pytest.mark.parametrize("channels", [1, 2, 6])
def test_flac_keeps_sound_and_tags(subtype, channels):
    original = make_flac(subtype, channels)
    restored, suffix = restore_sound(encode(original))
    assert suffix == ".flac"
    with (soundfile.SoundFile(io.BytesIO(original)) as a, soundfile.SoundFile(io.BytesIO(restored)) as b):
        assert (a.title, a.subtype, a.samplerate) == (b.title, b.subtype, b.samplerate)
        assert np.array_equal(a.read(dtype="int32"), b.read(dtype="int32"))
    wav = decode(encode(original))
    assert np.array_equal(soundfile.read(io.BytesIO(wav), dtype="int32")[0],
                          soundfile.read(io.BytesIO(original), dtype="int32")[0])
    assert reveal(encode(hide(original, b"hi").data)).data == b"hi"


def test_flac_without_tags():
    blocks, audio = flac.split(make_flac())
    bare = flac.join(blocks[:1], audio)
    assert restore_sound(encode(bare))[1] == ".flac"


def test_photo_in_flac_survives_becoming_a_picture():
    photo = smooth_photo()
    assert restore_photo(restore_sound(encode(sonify(photo, flac=True)))[0]) == photo


@pytest.mark.parametrize("file,width", [
    (make_compressed("mp3", "libmp3lame"), 2),
    (make_compressed("mp3", "libmp3lame", "mono", rate=22050), 2),
    (make_compressed("ipod", "aac"), 2),
    (make_compressed("ipod", "aac", "mono"), 2),
    (make_compressed("ipod", "alac", sample_format="s32p"), 3),
], ids=["mp3", "mp3 mono", "m4a", "m4a mono", "alac"])
def test_compressed_sounds(file, width):
    restored, suffix = restore_sound(encode(file))
    assert suffix == ".wav"
    x, rate = soundfile.read(io.BytesIO(restored), always_2d=True)
    assert soundfile.info(io.BytesIO(restored)).subtype == f"PCM_{width * 8}"
    assert abs(len(x) - rate) < 0.1 * rate
    for channel in x.T:  # the loudest frequency is still 440 Hz
        middle = channel[rate // 4 : rate // 4 + rate // 2]
        assert abs(np.abs(np.fft.rfft(middle)).argmax() * 2 - 440) <= 2
        assert abs(np.abs(middle).max() - 0.5) < 0.03
    result = hide(file, b"hi")
    assert result.suffix == ".wav" and reveal(result.data).data == b"hi"
    assert reveal(hide(make_wav(tone(300_000)), file, "x").data).data == file


def test_other_files_are_not_sounds():
    for start in (b"\xff\xd8\xff\xe0" + bytes(20), b"\0\0\0\x18ftypheic" + bytes(20), b"\x89PNG" + bytes(20), b""):
        assert not sounds.is_sound(start)
    for bad in (b"ID3" + bytes(50), b"\0\0\0\x18ftypM4A " + bytes(50), b"FORM\0\0\0\4AIFF",
                make_aiff(noise(100), 1, 16, b"ima4"), make_flac()[:3000],
                make_compressed("ipod", "aac")[:200]):
        with pytest.raises(Ds2pError):
            encode(bad)


def test_cli(tmp_path):
    source = tmp_path / "a.aiff"
    source.write_bytes(AIFFS["24"])
    assert main(["encode", str(source)]) == 0
    source.rename(tmp_path / "original")
    assert main(["decode", str(tmp_path / "a.dng")]) == 0
    assert source.read_bytes() == AIFFS["24"]
    assert main(["decode", str(tmp_path / "a.dng"), str(tmp_path / "a.wav")]) == 0
    assert soundfile.info(tmp_path / "a.wav").format == "WAV"
    assert main(["hide", str(source), "--text", "hi", "-o", str(tmp_path / "b.aif")]) == 0
