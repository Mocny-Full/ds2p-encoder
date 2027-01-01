"""Send files as sound, so that a microphone receives exactly the same file.

The sound is the one of the Android app; Modem.kt and AirTransfer.kt describe the format.
In short: blocks of the file and Reed-Solomon recovery blocks are sent in packets, each
with a chirp to find it, a convolutional code to repair it and a checksum to verify it.
"""

import hashlib
import struct
import zlib
from typing import Iterator, List, NamedTuple, Optional, Tuple

import numpy as np

from .errors import Ds2pError

RATE = 44100
MAX_FILE = 16_000_000
FAST, ROBUST = 2, 1  # bits per tone

# Modem
_FFT, _PREFIX = 1024, 256
_SYMBOL = _FFT + _PREFIX
_FIRST, _TONES = 24, 112  # 1034 to 5814 Hz
_BYTES = 280  # of a packet, with two empty ones at the end for the code
_CODED = _BYTES * 8 * 2
_EARLY = 96
_PLACES = np.arange(_CODED) * 1013 % _CODED  # sends neighbours far from each other
_BINS = np.arange(_FIRST, _FIRST + _TONES)

# Transfer
_BLOCK, _HEADER = 264, 10
_PACKET = _HEADER + _BLOCK + 4
_GROUP = 128
_TOTAL = 255  # different blocks per group


class AirFile(NamedTuple):
    name: str
    data: bytes


def _symbols(speed):
    return _CODED // (_TONES * speed)


def _length(speed):
    return (_symbols(speed) + 2) * _SYMBOL


# --- Reed-Solomon code against lost blocks


def _tables():
    exp, log = np.zeros(510, np.uint8), np.zeros(256, int)
    x = 1
    for i in range(255):
        exp[i] = exp[i + 255] = x
        log[x] = i
        x = x << 1 ^ (0x11D if x & 0x80 else 0)
    return exp, log


_EXP, _LOG = _tables()


def _times(values, factor):
    if factor == 0:
        return np.zeros_like(values)
    return np.where(values == 0, 0, _EXP[_LOG[values] + _LOG[factor]]).astype(np.uint8)


def _inverse(value):
    return int(_EXP[255 - _LOG[value]])


def _recovery(blocks, index, columns, start=0):
    """Add up data blocks, each times its factor in a recovery block: a Cauchy matrix."""
    out = np.zeros(_BLOCK, np.uint8) ^ start
    for column, block in zip(columns, blocks):
        out ^= _times(block, _inverse(index ^ column))
    return out


def _solve(blocks, count):
    """Return the data blocks from any `count` different blocks by their index."""
    missing = [i for i in range(count) if i not in blocks]
    known = [i for i in range(count) if i in blocks]
    indices = sorted(i for i in blocks if i >= count)[: len(missing)]
    rows = []
    for index in indices:
        value = _recovery([blocks[i] for i in known], index, known, blocks[index])
        factors = np.array([_inverse(index ^ column) for column in missing], np.uint8)
        rows.append(np.concatenate([factors, value]))
    for p in range(len(missing)):  # the pivots of a Cauchy matrix are never zero
        rows[p] = _times(rows[p], _inverse(int(rows[p][p])))
        for r in range(len(missing)):
            if r != p:
                rows[r] = rows[r] ^ _times(rows[p], int(rows[r][p]))
    solved = {column: row[len(missing):] for column, row in zip(missing, rows)}
    return [blocks[i] if i in blocks else solved[i] for i in range(count)]


# --- Convolutional code against wrong bits, constraint length 7


def _parity(register, taps):
    return np.bitwise_count(register & taps) & 1


def _convolve(bits):
    """Double the number of bits; the last 6 must be 0."""
    padded = np.concatenate([np.zeros(6, int), bits])
    register = sum(padded[6 - age : len(padded) - age] << 6 - age for age in range(7))
    return np.stack([_parity(register, 0x79), _parity(register, 0x5B)], axis=1).ravel()


_STATES = np.arange(64)
_BEFORE = _STATES << 1 & 63
_REGISTERS = np.stack([_STATES >> 5 << 6 | _BEFORE, _STATES >> 5 << 6 | _BEFORE | 1])
_SIGNS = 1.0 - 2 * np.stack([_parity(_REGISTERS, 0x79), _parity(_REGISTERS, 0x5B)])


def _viterbi(soft):
    """Find the most likely bits; `soft` is positive for a likely 0 and negative for a 1."""
    pairs = soft.reshape(-1, 2)
    gains = pairs[:, 0, None, None] * _SIGNS[0] + pairs[:, 1, None, None] * _SIGNS[1]
    score = np.full(64, -1e9)
    score[0] = 0
    choices = np.zeros((len(pairs), 64), bool)
    for i, gain in enumerate(gains):
        first = score[_BEFORE] + gain[0]
        second = score[_BEFORE | 1] + gain[1]
        choices[i] = second > first
        score = np.maximum(first, second)
    bits = np.zeros(len(pairs), np.uint8)
    state = 0
    for i in range(len(pairs) - 1, -1, -1):
        bits[i] = state >> 5
        state = state << 1 & 63 | int(choices[i, state])
    return bits


# --- Packets as sound


def _chirp(speed):
    t = np.arange(_FFT) / _FFT
    start, end = (1000, 5900) if speed == FAST else (5900, 1000)
    phase = 2 * np.pi * _FFT / RATE * (start * t + (end - start) * t * t / 2)
    return np.sin(phase) * np.minimum(1, 16 * np.minimum(t, 1 - t))


def _whitening():
    bits, register = np.zeros(_CODED, int), 0x5AA5
    for i in range(_CODED):
        bits[i] = register & 1
        register = register >> 1 ^ (0xB400 if register & 1 else 0)
    return bits


_CHIRPS = {speed: _chirp(speed) for speed in (FAST, ROBUST)}
_NOISE = _whitening()
_TURNS = np.array([1, -1, 3, -3]) * np.pi / 4


def _modulate(content, speed):
    bits = np.unpackbits(np.frombuffer(content.ljust(_BYTES, b"\0"), np.uint8)).astype(int)
    mixed = np.zeros(_CODED, int)
    mixed[_PLACES] = _convolve(bits) ^ _NOISE
    if speed == FAST:
        turns = _TURNS[mixed[::2] * 2 + mixed[1::2]]
    else:
        turns = np.pi * mixed
    start = np.pi * np.arange(_TONES) ** 2 / _TONES  # spreads the peaks of the tones
    phases = np.cumsum(np.vstack([start, turns.reshape(-1, _TONES)]), axis=0)
    spectrum = np.zeros((len(phases), _FFT), complex)
    spectrum[:, _BINS] = np.exp(1j * phases)
    waves = np.fft.ifft(spectrum).real * 0.22 * _FFT / np.sqrt(_TONES / 2)
    chirp = np.concatenate([_CHIRPS[speed] * 0.5, np.zeros(_PREFIX)])
    sound = np.concatenate([chirp, np.hstack([waves[:, -_PREFIX:], waves]).ravel()])
    return (np.clip(sound, -1, 1) * 32767).astype("<i2")


def _demodulate(sound, speed):
    """Return the most likely content of a packet. Only a checksum can tell if it is right."""
    windows = sound[_SYMBOL : _length(speed)].reshape(-1, _SYMBOL)
    tones = np.fft.fft(windows[:, _PREFIX - _EARLY :][:, :_FFT])[:, _BINS]
    change = tones[1:] * tones[:-1].conj()

    # The clocks of two devices differ, which turns high tones more than low ones.
    size = np.abs(change)
    unit = np.divide(change, size, out=np.zeros_like(change), where=size > 0)
    power = 2 * speed  # this power does not depend on the data any more
    votes = (unit**power * size).sum(axis=0) * (-1 if speed == FAST else 1)
    angles = np.arange(-60, 61) * 0.01 / (_FIRST + _TONES)
    fit = (np.exp(-1j * power * np.outer(angles, _BINS)) @ votes).real
    change = change * np.exp(-1j * angles[fit.argmax()] * _BINS)

    # Tones that are weak or disturbed count less.
    x, y = change.real, change.imag
    if speed == FAST:
        strength = (np.abs(x) + np.abs(y)).mean(axis=0) / 2
        error = ((np.abs(x) - strength) ** 2 + (np.abs(y) - strength) ** 2).mean(axis=0)
        values = np.stack([x, y], axis=2)
    else:
        strength = np.abs(x).mean(axis=0)
        error = ((np.abs(x) - strength) ** 2 + y**2).mean(axis=0)
        values = x[..., None]
    weight = np.divide(strength, error + strength**2 * 0.01, out=np.zeros(_TONES), where=strength > 0)
    soft = np.clip(values * weight[:, None], -50, 50).ravel()[_PLACES]
    return np.packbits(_viterbi(np.where(_NOISE == 1, -soft, soft))).tobytes()[: _BYTES - 2]


class _Listener:
    """Finds packets in a continuous sound."""

    BLOCK, TAPS = 8192, 257
    KERNEL = TAPS - 1 + _FFT - 1
    THRESHOLD = 0.08  # of 1, the square of a correlation
    NEAR = 600

    def __init__(self):
        t = np.arange(self.TAPS) - self.TAPS // 2
        low, high = 850 / RATE, 6050 / RATE  # only frequencies in between are used
        taps = 2 * high * np.sinc(2 * high * t) - 2 * low * np.sinc(2 * low * t)
        self.filter = np.fft.rfft(taps * np.hamming(self.TAPS), self.BLOCK)
        self.matchers = {s: self.filter * np.fft.rfft(c[::-1], self.BLOCK) for s, c in _CHIRPS.items()}
        self.input = np.zeros(self.KERNEL)
        self.sound = np.zeros(0)  # filtered
        self.offset = 0  # position of its first sample
        self.peaks = {}  # the best match with each chirp lately: speed -> (score, start)
        self.pending = []

    def add(self, samples) -> List[bytes]:
        self.input = np.concatenate([self.input, samples / 32768])
        found = []
        while len(self.input) >= self.BLOCK:
            found += self._process(self.input[: self.BLOCK])
            self.input = self.input[self.BLOCK - self.KERNEL :]
        return found

    def _process(self, block):
        spectrum = np.fft.rfft(block)
        before = len(self.sound)
        self.sound = np.append(self.sound, np.fft.irfft(spectrum * self.filter)[self.KERNEL :])
        end = self.offset + len(self.sound)
        recent = np.concatenate([np.zeros(_FFT), self.sound])[before:]
        sums = np.concatenate([[0], np.cumsum(recent**2)])
        energy = sums[_FFT + 1 :] - sums[1:-_FFT]
        first = self.offset + before - _FFT + 1  # start of a chirp that ends with the first new sample
        for speed, matcher in self.matchers.items():
            match = np.fft.irfft(spectrum * matcher)[self.KERNEL :]
            scores = np.where(energy > 1e-7, match**2 / (np.maximum(energy, 1e-7) * (_CHIRPS[speed] ** 2).sum()), 0)
            for i in np.flatnonzero(scores > self.THRESHOLD):
                self._expire(speed, first + i)
                if first + i >= 0 and scores[i] > self.peaks.get(speed, (0, 0))[0]:
                    self.peaks[speed] = (scores[i], int(first + i))
            self._expire(speed, first + len(scores))

        ready = [p for p in self.pending if p[0] + _length(p[1]) <= end]
        self.pending = [p for p in self.pending if p not in ready]
        found = [_demodulate(self.sound[start - self.offset :], speed) for start, speed in sorted(ready)]
        needed = min([p[0] for p in self.pending] + [p[1] for p in self.peaks.values()] + [end - _FFT])
        drop = max(0, needed - self.offset)
        self.sound = self.sound[drop:]
        self.offset += drop
        return found

    def _expire(self, speed, now):
        if speed in self.peaks and now - self.peaks[speed][1] > self.NEAR:
            self.pending.append((self.peaks.pop(speed)[1], speed))


# --- Whole files


class AirSender:
    """Turns a file into packets of sound: 16-bit mono at `RATE`.

    Iterating never ends: after the file, recovery packets follow, any of which replaces
    any lost packet of its group. At least `packets` of them must be received.
    """

    def __init__(self, data: bytes, name: str, speed: int = FAST):
        if len(data) > MAX_FILE:
            raise Ds2pError("the file is too large to be sent as sound")
        title = name.encode()
        while len(title) > 255:  # keeps the extension
            name = name[1:]
            title = name.encode()
        packed = zlib.compress(data, 9)
        small = len(packed) < len(data)
        content = bytes([len(title)]) + title + hashlib.sha256(data).digest() + bytes([small])
        content += packed if small else data
        self.speed = speed
        self.packets = -(-len(content) // _BLOCK)
        self._start = struct.pack("<II", zlib.crc32(content), len(content))[:7]
        padded = np.frombuffer(content.ljust(self.packets * _BLOCK, b"\0"), np.uint8).reshape(-1, _BLOCK)
        count = -(-self.packets // _GROUP)
        self._groups = [padded[g::count] for g in range(count)]

    @property
    def seconds(self) -> float:
        """How long it takes at least."""
        return self.packets * _length(self.speed) / RATE

    def __iter__(self) -> Iterator[np.ndarray]:
        while True:
            for number in range(len(self._groups) * _TOTAL):
                index, group = divmod(number, len(self._groups))
                blocks = self._groups[group]
                if index < len(blocks):
                    block = blocks[index]
                else:
                    block = _recovery(blocks, index, range(len(blocks)))
                packet = self._start + number.to_bytes(3, "little") + block.tobytes()
                yield _modulate(packet + struct.pack("<I", zlib.crc32(packet)), self.speed)


class _Transfer:
    def __init__(self, length):
        self.length = length
        self.blocks = -(-length // _BLOCK)
        self.groups = [{} for _ in range(-(-self.blocks // _GROUP))]
        self.done = False

    def count(self, group):
        return -(-(self.blocks - group) // len(self.groups))

    @property
    def received(self):
        return sum(len(group) for group in self.groups)

    def content(self):
        solved = [_solve(blocks, self.count(g)) for g, blocks in enumerate(self.groups)]
        parts = [solved[i % len(solved)][i // len(solved)].tobytes() for i in range(self.blocks)]
        return b"".join(parts)[: self.length]


class AirReceiver:
    """Listens for files from `AirSender` or the Android app."""

    def __init__(self):
        self._listener = _Listener()
        self._transfers = {}
        self.progress: Optional[Tuple[int, int]] = None  # received and needed packets of the last file

    def add(self, samples: np.ndarray) -> List[AirFile]:
        """Take the next 16-bit samples at `RATE` and return files that have become complete."""
        files = [self._packet(packet) for packet in self._listener.add(samples)]
        return [file for file in files if file]

    def _packet(self, packet):
        if zlib.crc32(packet[:-4]) != int.from_bytes(packet[-4:], "little"):
            return None
        length = int.from_bytes(packet[4:7], "little")
        number = int.from_bytes(packet[7:10], "little")
        if not 34 <= length <= MAX_FILE + 1000:
            return None
        key = packet[:7]
        transfer = self._transfers.pop(key, None) or _Transfer(length)
        self._transfers[key] = transfer  # now the latest
        while len(self._transfers) > 4:
            del self._transfers[next(iter(self._transfers))]
        index, group = divmod(number, len(transfer.groups))
        if transfer.done or index >= _TOTAL:
            return None
        blocks = transfer.groups[group]
        if len(blocks) < transfer.count(group):  # more than enough are of no use
            blocks.setdefault(index, np.frombuffer(packet[_HEADER:-4], np.uint8))
        self.progress = (transfer.received, transfer.blocks)
        if transfer.received < transfer.blocks:
            return None
        content = transfer.content()
        transfer.done = True
        transfer.groups = [{} for _ in transfer.groups]
        return _open(content) if zlib.crc32(content) == int.from_bytes(packet[:4], "little") else None


def _open(content):
    at = 1 + content[0]
    if at + 33 > len(content):
        return None
    data = content[at + 33 :]
    if content[at + 32]:
        # Anyone can play sounds to a microphone: do not unpack more than can be sent.
        unpacker = zlib.decompressobj()
        try:
            data = unpacker.decompress(data, MAX_FILE)
        except zlib.error:
            return None
        if not unpacker.eof:
            return None
    if hashlib.sha256(data).digest() != content[at : at + 32]:
        return None
    return AirFile(content[1:at].decode(errors="replace"), data)
