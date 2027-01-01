import io
import sys
import types
import zlib
from itertools import islice

import numpy as np
import pytest
import soundfile

from ds2p import AirReceiver, AirSender, Ds2pError, air
from ds2p.air import FAST, RATE, ROBUST
from ds2p.cli import main

RNG = np.random.default_rng(4)
SILENCE = np.zeros(20_000)


def room(sound, echoes=(), reverb=0.0, snr=40.0, ppm=0.0, gain=0.1, hum=0.0):
    """What a microphone hears: echoes, noise, a clock that runs differently, and hum."""
    response = np.zeros(8192)
    response[0] = 1
    for delay, strength in echoes:
        response[delay] += strength
    if reverb:
        tail = RNG.normal(size=8000) * 10 ** (-3 * np.arange(8000) / 13_000)
        tail[:50] = 0
        response[:8000] += tail * reverb / np.sqrt((tail**2).sum())
    size = len(sound) + len(response)
    wet = np.fft.irfft(np.fft.rfft(sound, size) * np.fft.rfft(response, size), size)
    places = np.arange(0, size - 1, 1 + ppm / 1e6)
    power = np.sqrt((np.asarray(sound, float) ** 2).mean())
    heard = np.interp(places, np.arange(size), wet)
    heard += RNG.normal(size=len(places)) * power * 10 ** (-snr / 20)
    heard += np.sin(2 * np.pi * 100 * np.arange(len(places)) / RATE) * power * hum
    return np.clip(heard * gain, -32768, 32767).astype(np.int16)


NEAR = [(40, 0.5), (90, -0.35), (150, 0.2)]
ROOMS = {
    "clean": {}, "quiet": dict(gain=0.003), "echo": dict(echoes=NEAR, snr=20),
    "fast clock": dict(echoes=NEAR, snr=20, ppm=200), "slow clock": dict(echoes=NEAR, snr=20, ppm=-200),
    "hum": dict(hum=3, snr=20), "reverb": dict(reverb=0.5, snr=20), "noise": dict(snr=3),
}


@pytest.mark.parametrize("name, speed", [
    *((name, speed) for name in ROOMS for speed in (FAST, ROBUST)), ("strong noise", ROBUST),
])
def test_packets_survive_the_room(name, speed):
    packets = [RNG.bytes(278) for _ in range(10)]
    sound = np.concatenate([air._modulate(p, speed) for p in packets])
    found = air._Listener().add(np.concatenate([np.zeros(3000), room(sound, **ROOMS.get(name, dict(snr=0))), SILENCE]))
    assert len(set(packets) & set(found)) >= 9


@pytest.mark.parametrize("count", [1, 2, 7, 128])
def test_any_blocks_are_enough(count):
    data = RNG.integers(0, 256, (count, 264), np.uint8)
    for _ in range(3):
        kept = RNG.permutation(255)[:count].tolist()
        blocks = {i: data[i] if i < count else air._recovery(data, i, range(count)) for i in kept}
        assert np.array_equal(air._solve(blocks, count), data)


@pytest.mark.parametrize("size, speed", [(0, FAST), (1, ROBUST), (3000, ROBUST), (40_000, FAST)])
def test_files_arrive_unchanged(size, speed):
    data = RNG.bytes(size)
    sender = AirSender(data, "zdjęcie.jpg", speed)
    pieces = list(islice(sender, sender.packets * 5 // 4 + 3))
    for i in range(3, len(pieces), 7):  # some are lost, in every group
        pieces[i] = RNG.normal(size=len(pieces[i])) * 5000
    sound = np.concatenate([*pieces, SILENCE])
    receiver = AirReceiver()
    files = [f for i in range(0, len(sound), 4096) for f in receiver.add(sound[i : i + 4096])]
    assert files == [("zdjęcie.jpg", data)]  # only once
    assert receiver.progress == (sender.packets, sender.packets)


def test_no_file_in_noise():
    receiver = AirReceiver()
    assert receiver.add(RNG.normal(size=RATE * 10) * 3000) == []
    assert receiver.progress is None


def test_limits():
    with pytest.raises(Ds2pError, match="too large"):
        AirSender(bytes(air.MAX_FILE + 1), "x")
    bomb = b"\x01x" + bytes(32) + b"\x01" + zlib.compress(bytes(air.MAX_FILE + 1))
    assert air._open(bomb) is None
    assert AirSender(b"", "ż" * 300 + ".jpg").packets == 2


def test_cli_with_recordings(tmp_path, capsys, monkeypatch):
    monkeypatch.chdir(tmp_path)
    data = RNG.bytes(1500)
    (tmp_path / "a.bin").write_bytes(data)
    assert main(["send", "a.bin", "--save", "a.wav"]) == 0
    assert main(["send", "a.bin", "--save", "a.wav"]) == 1  # exists
    assert main(["listen", "--recording", "a.wav"]) == 0
    assert (tmp_path / "a (1).bin").read_bytes() == data
    assert main(["listen", "b.bin", "--recording", "a.wav"]) == 0
    assert (tmp_path / "b.bin").read_bytes() == data
    capsys.readouterr()
    assert main(["listen", "b.bin", "--recording", "a.wav"]) == 1
    assert "already exists" in capsys.readouterr().err

    # Other rates, channels and formats, and a compressed one.
    sound, _ = soundfile.read("a.wav")
    places = np.arange(int(len(sound) * 48 / 44.1)) * 44.1 / 48
    other = np.interp(places, np.arange(len(sound)), sound)
    soundfile.write("c.flac", np.stack([other, other], axis=1), 48000, subtype="PCM_24")
    soundfile.write("d.wav", other, 48000, subtype="FLOAT")
    soundfile.write("e.mp3", sound, RATE)
    for name in ("c.flac", "d.wav", "e.mp3"):
        assert main(["listen", "x.bin", "-f", "--recording", name]) == 0, name
        assert (tmp_path / "x.bin").read_bytes() == data

    soundfile.write("short.wav", sound[: RATE * 2], RATE)
    soundfile.write("empty.wav", sound[:0], RATE)
    capsys.readouterr()
    assert main(["listen", "--recording", "short.wav"]) == 1
    assert "not complete" in capsys.readouterr().err
    assert main(["listen", "--recording", "empty.wav"]) == 1
    assert "no file" in capsys.readouterr().err


class Cable:
    """A stand-in for sounddevice that lets the microphone hear the loudspeaker."""

    class PortAudioError(Exception):
        pass

    def __init__(self):
        self.sound = io.BytesIO()
        self.limit = 12

    def OutputStream(self, *_, **__):
        return self

    InputStream = OutputStream

    def __enter__(self):
        return self

    def __exit__(self, *_):
        pass

    def write(self, piece):
        if self.limit == 0:
            raise KeyboardInterrupt
        self.limit -= 1
        self.sound.write(piece.tobytes())

    def read(self, count):
        part = np.frombuffer(self.sound.read(count * 2), np.int16)
        return np.pad(part, (0, count - len(part)))[:, None], False


def test_cli_live(tmp_path, monkeypatch, capsys):
    monkeypatch.chdir(tmp_path)
    cable = Cable()
    monkeypatch.setitem(sys.modules, "sounddevice", cable)
    data = RNG.bytes(1500)
    (tmp_path / "a.bin").write_bytes(data)
    assert main(["send", "a.bin"]) == 0
    cable.sound.seek(0)
    assert main(["listen", "b.bin"]) == 0
    assert (tmp_path / "b.bin").read_bytes() == data

    def broken(*_, **__):
        raise cable.PortAudioError("no device")

    monkeypatch.setitem(sys.modules, "sounddevice", types.SimpleNamespace(
        PortAudioError=cable.PortAudioError, OutputStream=broken, InputStream=broken))
    assert main(["send", "a.bin"]) == main(["listen"]) == 1
    assert "no device" in capsys.readouterr().err
    monkeypatch.setitem(sys.modules, "sounddevice", None)
    assert main(["listen"]) == 1
    assert "pip install" in capsys.readouterr().err


@pytest.mark.parametrize("name", ["../../evil.sh", "..", "a\x1bb", ""])
def test_unsafe_names(name, tmp_path, monkeypatch):
    inside = tmp_path / "x" / "y"
    inside.mkdir(parents=True)
    monkeypatch.chdir(inside)
    sender = AirSender(b"hi", name)
    monkeypatch.setitem(sys.modules, "sounddevice", cable := Cable())
    for piece in islice(sender, 3):
        cable.write(piece)
    cable.sound.seek(0)
    assert main(["listen"]) == 0
    assert [p.name for p in tmp_path.rglob("*") if p.is_file()] == ["evil.sh" if "evil" in name else "received.bin"]
    assert len(list(inside.iterdir())) == 1
