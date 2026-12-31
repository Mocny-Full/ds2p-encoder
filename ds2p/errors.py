class Ds2pError(Exception):
    """The input cannot be converted."""


class ChecksumError(Ds2pError):
    """The decoded audio is not identical to the WAV that was encoded."""
