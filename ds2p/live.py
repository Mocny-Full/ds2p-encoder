"""The loudspeaker and the microphone of this computer."""

import numpy as np

from .air import RATE
from .errors import Ds2pError


def _library():
    try:
        import sounddevice
    except ImportError as e:
        raise Ds2pError("live sound needs the package 'sounddevice': pip install sounddevice") from e
    except OSError as e:  # comes with the package on Windows and macOS
        raise Ds2pError("live sound needs PortAudio, e.g. on Debian or Ubuntu: apt install libportaudio2") from e
    return sounddevice


def _device(name):
    return int(name) if name is not None and name.isdigit() else name


def play(pieces, device=None):
    """Play arrays of 16-bit mono samples one after another."""
    library = _library()
    try:
        with library.OutputStream(RATE, device=_device(device), channels=1, dtype="int16", latency="high") as stream:
            for piece in pieces:
                stream.write(piece.astype(np.int16))
    except (library.PortAudioError, ValueError) as e:
        raise Ds2pError(f"the loudspeaker cannot be used: {e}") from e


def record(device=None):
    """Yield what the microphone hears in arrays of 16-bit samples, without end."""
    library = _library()
    try:
        with library.InputStream(RATE, device=_device(device), channels=1, dtype="int16", latency="high") as stream:
            while True:
                yield stream.read(4096)[0][:, 0]
    except (library.PortAudioError, ValueError) as e:
        raise Ds2pError(f"the microphone cannot be used: {e}") from e
