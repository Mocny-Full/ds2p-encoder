"""Password protection: AES-256-GCM with a key derived by scrypt."""

import hashlib
import os
import unicodedata

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from .errors import Ds2pError, PasswordError

SALT, NONCE, TAG = 16, 12, 16
OVERHEAD = SALT + NONCE + TAG


def _cipher(password: str, salt: bytes) -> AESGCM:
    if not password:
        raise Ds2pError("the password is empty")
    # The same letters can be typed as different code points on other systems.
    secret = unicodedata.normalize("NFC", password).encode()
    # Uses 128 MB on purpose: it makes guessing passwords slow and expensive.
    return AESGCM(hashlib.scrypt(secret, salt=salt, n=2**17, r=8, p=1, maxmem=2**28, dklen=32))


def encrypt(data: bytes, password: str) -> bytes:
    salt, nonce = os.urandom(SALT), os.urandom(NONCE)
    return salt + nonce + _cipher(password, salt).encrypt(nonce, data, None)


def decrypt(data: bytes, password: str) -> bytes:
    if len(data) < OVERHEAD:
        raise Ds2pError("the hidden data is damaged")
    salt, nonce, rest = data[:SALT], data[SALT : SALT + NONCE], data[SALT + NONCE :]
    try:
        return _cipher(password, salt).decrypt(nonce, rest, None)
    except InvalidTag as e:
        raise PasswordError("wrong password") from e
