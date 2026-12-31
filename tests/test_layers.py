import itertools

import numpy as np
import pytest
from test_pictures import PICTURES
from test_sounds import make_flac
from test_steg import COVERS

from ds2p import (
    ChecksumError, Ds2pError, Item, Layer, PasswordError, find, hide, hide_all, picture_to_sound, reveal, sound_to_picture, space,
)
from ds2p.cli import main
from ds2p.covers import open_cover

RNG = np.random.default_rng(9)
SETS = [c for n in (1, 2, 3) for c in itertools.combinations((1, 2, 3), n)]
SPLITS = [[(1,), (2,), (3,)], [(3,), (1,), (2,)], [(1, 2), (3,)], [(1, 3), (2,)], [(2, 3), (1,)], [(1,), (3,)]]


def noise(size):
    return RNG.bytes(size)


@pytest.mark.parametrize("bits", SETS)
@pytest.mark.parametrize("cover", COVERS.values(), ids=COVERS)
def test_every_combination_of_bits(cover, bits):
    room = space(cover)[len(bits)]
    secret = noise(room - 7)  # two bytes for the length of the name and the name itself
    result = hide(cover, secret, "x.bin", bits)
    assert (result.planes, result.used, result.space) == (bits, room, room)
    assert find(result.data) == [Layer(bits, room, False)]
    assert reveal(result.data) == reveal(result.data, bits=bits) == (secret, "x.bin")
    changed = open_cover(cover).low ^ open_cover(result.data).low
    assert np.bitwise_or.reduce(changed) == sum(1 << bit - 1 for bit in bits)
    with pytest.raises(Ds2pError, match="not enough space"):
        hide(cover, secret + b"x", "x.bin", bits)


@pytest.mark.parametrize("split", SPLITS)
@pytest.mark.parametrize("cover", COVERS.values(), ids=COVERS)
def test_several_at_once(cover, split):
    items = [Item(noise(space(cover)[len(bits)] - 3), str(n), bits) for n, bits in enumerate(split)]
    results = hide_all(cover, items)
    assert len({r.data for r in results}) == 1
    data = results[0].data
    assert [layer.bits for layer in find(data)] == sorted(split)
    for item in items:
        assert reveal(data, bits=item.bits) == (item.secret, item.name)
    # The same one after another.
    data = cover
    for item in items:
        data = hide(data, *item).data
    for item in items:
        assert reveal(data, bits=item.bits) == (item.secret, item.name)


def test_free_bits_are_used_by_default():
    cover = make_flac()
    data = hide(cover, b"one").data
    result = hide(data, b"two", password="p")
    assert result.planes == (2,)
    big = noise(space(cover)[1] - 5)
    assert hide(data, big + b"x" * 10).planes == (2, 3)
    data = hide(result.data, b"three").data
    assert find(data) == [Layer((1,), 5, False), Layer((2,), 50, True), Layer((3,), 7, False)]
    assert [reveal(data, "p", b).data for b in (1, (2,), (3,))] == [b"one", b"two", b"three"]
    with pytest.raises(PasswordError):
        reveal(data, bits=(2,))
    with pytest.raises(Ds2pError, match="all three bits"):
        hide(data, b"four")
    # Those with a free choice make room for the others.
    results = hide_all(cover, [Item(b"a"), Item(b"b", bits=(1, 2))])
    assert [r.planes for r in results] == [(3,), (1, 2)]


def test_rejects():
    cover = make_flac()
    data = hide(cover, b"one", bits=(1, 3)).data
    for bits in (1, 2, 3, (3,), (1, 2)):
        with pytest.raises(Ds2pError, match="already holds"):
            hide(data, b"x", bits=bits)
    assert reveal(hide(data, b"x", bits=(2,)).data).data == b"one"
    with pytest.raises(Ds2pError, match="more than one"):
        hide_all(cover, [Item(b"a", bits=(1, 2)), Item(b"b", bits=(2,))])
    for bits in ((), (0,), (1, 4), 4, 0):
        with pytest.raises(Ds2pError, match="must be 1, 2 or 3"):
            hide(cover, b"x", bits=bits)
    with pytest.raises(Ds2pError, match="nothing to hide"):
        hide_all(cover, [])
    with pytest.raises(Ds2pError, match="nothing is hidden on bit 2"):
        reveal(data, bits=(2,))
    assert find(cover) == []


def test_damage_stays_in_its_layer():
    opened = open_cover(PICTURES["rgb"])
    data = hide_all(PICTURES["rgb"], [Item(b"a" * 9, bits=(1,)), Item(noise(50), bits=(2,))])[0].data
    opened = open_cover(data)
    opened.low[400] ^= 2
    data = opened.build(opened.low)
    assert reveal(data, bits=1).data == b"a" * 9
    with pytest.raises(ChecksumError):
        reveal(data, bits=(2,))


@pytest.mark.parametrize("mono", [False, True])
def test_layers_from_picture_and_its_sound(mono):
    picture = hide(PICTURES["alpha"], b"in the picture", bits=(2,)).data
    sound = hide(picture_to_sound(picture, mono=mono), b"in the sound").data
    for file in (sound, sound_to_picture(sound)):
        assert [layer.bits for layer in find(file)] == [(1,), (2,)]
        assert reveal(file, bits=(1,)).data == b"in the sound"
        assert reveal(file, bits=(2,)).data == b"in the picture"
        with pytest.raises(Ds2pError, match="already holds"):
            hide(file, b"x", bits=2)


def test_cli(tmp_path, capsys):
    cover, a, b = tmp_path / "c.flac", tmp_path / "a.bin", tmp_path / "b.bin"
    cover.write_bytes(make_flac())
    a.write_bytes(noise(500))
    b.write_bytes(noise(900))
    hidden = tmp_path / "c-hidden.flac"
    assert main(["hide", str(cover), "--layer", "1", str(a), "--layer", "3,2", str(b)]) == 0
    assert "bits 2 and 3" in capsys.readouterr().out
    originals = a.read_bytes(), b.read_bytes()
    a.unlink()
    assert main(["reveal", str(hidden)]) == 1  # b is still there, but a gets revealed
    assert a.read_bytes() == originals[0]
    assert "already exists" in capsys.readouterr().err
    b.unlink()
    assert main(["reveal", str(hidden), "--layer", "2,3"]) == 0
    assert b.read_bytes() == originals[1]
    assert main(["reveal", str(hidden), str(tmp_path / "x")]) == 1
    assert "several secrets" in capsys.readouterr().err
    assert main(["reveal", str(hidden), str(tmp_path / "x"), "--layer", "1"]) == 0
    assert main(["space", str(hidden)]) == 0
    assert "Hidden on bits 2 and 3" in capsys.readouterr().out
    # Texts, one of them with a password.
    key = tmp_path / "key"
    key.write_text("p")
    first, second = tmp_path / "1.flac", tmp_path / "2.flac"
    assert main(["hide", str(cover), "--layer-text", "2", "open", "-o", str(first)]) == 0
    assert main(["hide", str(first), "--text", "locked", "--password-file", str(key), "-o", str(second)]) == 0
    capsys.readouterr()
    assert main(["reveal", str(second)]) == 1
    captured = capsys.readouterr()
    assert captured.out == "bit 2: open\n" and "bit 1: " in captured.err
    assert main(["reveal", str(second), "--password-file", str(key)]) == 0
    assert capsys.readouterr().out == "bit 1: locked\nbit 2: open\n"
    for wrong in (["--layer", "4", str(a)], ["--layer", "x", str(a)], ["--layer", "1", str(a), "--text", "t"],
                  ["--layer", "1", str(a), "--bits", "2"], []):
        assert main(["hide", str(cover), *wrong, "-f"]) == 1
