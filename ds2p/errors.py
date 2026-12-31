class Ds2pError(Exception):
    """The input cannot be converted."""


class ChecksumError(Ds2pError):
    """The decoded file is not identical to the original."""


class NoSoundError(Ds2pError):
    """The DNG was not made by ds2p."""

    def __init__(self):
        super().__init__("this DNG contains no ds2p sound data")


class PasswordError(Ds2pError):
    """A password is needed or wrong."""
