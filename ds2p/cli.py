import argparse
import getpass
import sys
from itertools import islice
from pathlib import Path

import numpy as np

from . import air, live, sounds, steg, wav
from .codec import ChecksumError, decode, encode
from .direct import is_direct, picture_to_sound, sound_to_picture
from .errors import Ds2pError, NoSoundError, PasswordError
from .flac import is_flac
from .photo import DEFAULT_RATE, photo_suffix, restore_photo, sonify
from .sounds import restore
from .wav import is_wav


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        prog="ds2p", description="Convert sound to pictures and back."
    )
    commands = parser.add_subparsers(dest="command", required=True)
    enc = commands.add_parser("encode", help="sound (WAV, FLAC, AIFF, MP3, M4A) -> DNG")
    dec = commands.add_parser("decode", help="file made by ds2p -> the original sound or photo")
    son = commands.add_parser("sonify", help="photo (DNG, JPEG, PNG) -> WAV or FLAC, one sample per pixel")
    son.add_argument("--sound-only", action="store_true",
                     help="leave the photo out of the sound; it cannot be decoded")
    son.add_argument("--direct", action="store_true",
                     help="JPEG or PNG only: put the colours of every pixel into the sound itself, "
                          "so that decode rebuilds the picture from the sound, with all changes")
    for sub, suffix in ((enc, ".dng"), (dec, None), (son, ".wav")):
        sub.add_argument("input", type=Path)
        sub.add_argument("output", type=Path, nargs="?",
                         help=f"default: input name with {suffix or 'the original type'}")
        sub.add_argument("-f", "--force", action="store_true",
                         help="overwrite an existing output file")
        sub.set_defaults(suffix=suffix)
    enc.add_argument("--width", type=int, 
                     help="picture width in pixels, rounded up to a multiple of 16")
    dec.add_argument("--no-verify", action="store_true",
                     help="decode even if the file was edited or damaged")
    son.add_argument("--rate", type=int, default=DEFAULT_RATE,
                     help="sample rate in Hz; lower is slower and deeper (default: %(default)s)")
    son.add_argument("--mono", action="store_true",
                     help="one channel instead of left and right half of the photo")
    son.add_argument("--flac", action="store_true",
                     help="write FLAC, which is smaller (implied by a .flac output name)")
    _add_steganography(commands)
    _add_live(commands)
    args = parser.parse_args(argv)
    if args.command == "sonify" and args.direct and args.sound_only:
        parser.error("--direct never stores a copy of the photo, so --sound-only has no meaning")

    if "run" in args:
        try:
            return args.run(args)
        except FileExistsError as e:
            print(f"ds2p: {e.filename} already exists (use --force to overwrite)", file=sys.stderr)
        except (Ds2pError, OSError) as e:
            print(f"ds2p: {e}", file=sys.stderr)
        return 1

    output = args.output
    try:
        source = args.input.read_bytes()
        if args.command == "encode":
            result = encode(source, args.width)
        elif args.command == "sonify":
            flac = args.flac or (output is not None and output.suffix.lower() == ".flac")
            if args.direct:
                result = picture_to_sound(source, args.rate, flac, args.mono)
            else:
                result = sonify(source, args.rate, keep_photo=not args.sound_only,
                                flac=flac, mono=args.mono)
            args.suffix = ".flac" if flac else ".wav"
        elif is_direct(source):
            result, args.suffix = sound_to_picture(source), ".png"
        elif is_wav(source) or is_flac(source):
            result = restore_photo(source, verify=not args.no_verify)
            args.suffix = photo_suffix(result)
        else:
            result, args.suffix = decode(source, verify=not args.no_verify), ".wav"
            if output is None or output.suffix.lower() != ".wav":
                result, args.suffix = restore(result)
        output = output or args.input.with_suffix(args.suffix)
        with open(output, "wb" if args.force else "xb") as f:
            f.write(result)
    except FileExistsError:
        print(f"ds2p: {output} already exists (use --force to overwrite)", file=sys.stderr)
        return 1
    except ChecksumError as e:
        print(f"ds2p: {e} (use --no-verify to decode anyway)", file=sys.stderr)
        return 1
    except NoSoundError as e:
        print(f"ds2p: {e} (use 'ds2p sonify' to turn a photo into sound)", file=sys.stderr)
        return 1
    except (Ds2pError, OSError) as e:
        print(f"ds2p: {e}", file=sys.stderr)
        return 1
    print(f"{args.input} -> {output} ({len(result):,} bytes)")
    return 0


def _add_steganography(commands):
    cover_help = "sound or picture: WAV, FLAC, AIFF, MP3, M4A, DNG, PNG, JPEG, ..."

    space = commands.add_parser("space", help="show how much can be hidden in a file")
    space.add_argument("cover", type=Path, help=cover_help)
    space.add_argument("secret", type=Path, nargs="?", help="check whether this file fits")
    space.set_defaults(run=_space)

    hide = commands.add_parser("hide", help="hide a sound, picture, text or other file")
    hide.add_argument("cover", type=Path, help=cover_help)
    hide.add_argument("secret", type=Path, nargs="?", help="file to hide")
    hide.add_argument("--text", help="hide this text instead of a file")
    hide.add_argument("--bits", type=int, choices=steg.MODES,
                      help="lowest bits to use per sample: more space, but easier to "
                           "notice (default: as few as possible)")
    hide.add_argument("--layer", nargs=2, action="append", metavar=("BITS", "FILE"), default=[],
                      help="hide this file on single bits, e.g. 1 or 2,3; repeat for several files")
    hide.add_argument("--layer-text", nargs=2, action="append", metavar=("BITS", "TEXT"), default=[],
                      help="the same for a text")
    _add_password(hide, "encrypt the secret; asks for a password")
    hide.add_argument("-o", "--output", type=Path, help="default: <cover>-hidden.<type>")
    hide.add_argument("-f", "--force", action="store_true",
                      help="overwrite an existing output file")
    hide.set_defaults(run=_hide)

    reveal = commands.add_parser("reveal", help="get the hidden file or text back")
    reveal.add_argument("input", type=Path)
    reveal.add_argument("output", type=Path, nargs="?",
                        help="default: original name of the hidden file; text is printed")
    reveal.add_argument("--layer", metavar="BITS",
                        help="only what is hidden on these bits, e.g. 1 or 2,3 (default: everything)")
    _add_password(reveal, "ask for the password first (otherwise only if needed)")
    reveal.add_argument("-f", "--force", action="store_true",
                        help="overwrite an existing output file")
    reveal.set_defaults(run=_reveal)


def _add_live(commands):
    send = commands.add_parser("send", help="send a file as sound to a phone or computer nearby")
    send.add_argument("input", type=Path)
    send.add_argument("--robust", action="store_true", help="half as fast, for noise and echo")
    send.add_argument("--save", type=Path, metavar="WAV", help="write the sound to a file instead of playing it")
    send.add_argument("--device", help="loudspeaker, by number or part of its name")
    send.add_argument("-f", "--force", action="store_true", help="overwrite an existing output file")
    send.set_defaults(run=_send)

    listen = commands.add_parser("listen", help="receive a file that is sent as sound")
    listen.add_argument("output", type=Path, nargs="?", help="default: the name of the file that is sent")
    listen.add_argument("--recording", type=Path, metavar="FILE", help="take the sound from a file")
    listen.add_argument("--device", help="microphone, by number or part of its name")
    listen.add_argument("-f", "--force", action="store_true", help="overwrite an existing output file")
    listen.set_defaults(run=_listen)


def _add_password(command, text):
    group = command.add_mutually_exclusive_group()
    # Takes no value: a password on the command line stays in the shell history.
    group.add_argument("--password", action="store_true", help=text)
    group.add_argument("--password-file", type=Path, metavar="FILE",
                       help="read the password from the first line of a file")


def _password(args, confirm=False):
    if args.password_file:
        try:
            lines = args.password_file.read_text("utf-8-sig").splitlines()
        except UnicodeDecodeError as e:
            raise Ds2pError(f"{args.password_file} is not a text file") from e
        password = lines[0] if lines else ""
    elif args.password:
        password = _ask("Password: ")
        if confirm and password and _ask("Repeat password: ") != password:
            raise Ds2pError("the passwords are different")
    else:
        return None
    if not password:
        raise Ds2pError("the password is empty")
    return password


def _ask(prompt):
    try:
        return getpass.getpass(prompt)
    except EOFError as e:
        raise Ds2pError("no password was entered") from e


def _size(count):
    for unit in ("bytes", "KB", "MB"):
        if count < 1000:
            break
        count /= 1000
    else:
        unit = "GB"
    return f"{count:.0f} {unit}" if unit == "bytes" else f"{count:.1f} {unit}"


def _space(args):
    cover = args.cover.read_bytes()
    room = steg.space(cover)
    needed = None
    if args.secret:
        needed = len(steg.pack(args.secret.read_bytes(), args.secret.name)[1])
        print(f"{args.secret} needs {_size(needed)} (compressed)")
    print(f"Space in {args.cover}:")
    for bits, size in room.items():
        seconds = size / (44100 * 4)
        line = f"  {bits}-bit mode: {_size(size):>10}  = {seconds:,.1f} s of CD-quality sound"
        if needed is not None:
            line += "  -> fits" if needed <= size else "  -> too small"
        print(line)
    print(f"Every single bit offers {_size(room[1])} for a secret of its own (see hide --layer).")
    _list(steg.find(cover))
    return 0


def _list(layers):
    for layer in layers:
        print(f"Hidden on {steg.describe(layer.bits)}: {_size(layer.size)}"
              + (", encrypted" if layer.encrypted else ""))


def _bits(text):
    try:
        return tuple(int(bit) for bit in text.split(","))
    except ValueError as e:
        raise Ds2pError(f"'{text}' does not name bits; use e.g. 1 or 2,3") from e


def _hide(args):
    items = [(Path(file).read_bytes(), Path(file).name, _bits(bits)) for bits, file in args.layer]
    items += [(text.encode(), "", _bits(bits)) for bits, text in args.layer_text]
    if (args.text is not None) + (args.secret is not None) != (0 if items else 1):
        raise Ds2pError("give either a file to hide, --text, or one or more --layer and --layer-text")
    if items and args.bits:
        raise Ds2pError("--bits has no meaning with --layer")
    if args.text is not None:
        items = [(args.text.encode(), "", args.bits)]
    elif args.secret is not None:
        items = [(args.secret.read_bytes(), args.secret.name, args.bits)]
    cover = args.cover.read_bytes()
    password = _password(args, confirm=True)
    results = steg.hide_all(cover, [steg.Item(*item, password) for item in items])
    result = results[0]
    output = args.output or args.cover.with_name(f"{args.cover.stem}-hidden{result.suffix}")
    suffix = output.suffix.lower()
    if {".aif": ".aiff", ".aifc": ".aiff"}.get(suffix, suffix) != result.suffix:
        raise Ds2pError(f"the output for this cover must be a {result.suffix} file")
    _write(output, result.data, args.force)
    for result in results:
        print(f"{output}: {_size(result.used)} hidden on {steg.describe(result.planes)}, "
              f"{result.used / result.space:.1%} of {_size(result.space)}"
              + (", encrypted" if password else ""))
    return 0


def _reveal(args):
    source = args.input.read_bytes()
    layers = steg.find(source)
    if args.layer:
        wanted = [tuple(sorted(set(_bits(args.layer))))]
    else:
        wanted = [layer.bits for layer in layers] or [None]  # None explains that there is nothing
    if len(wanted) > 1 and args.output:
        _list(layers)
        raise Ds2pError("this file holds several secrets; choose one for this output with --layer")
    password = _password(args)
    failed = False
    for bits in wanted:
        where = f"{steg.describe(bits)}: " if len(wanted) > 1 else ""
        try:
            try:
                secret = steg.reveal(source, password, bits)
            except PasswordError:
                # Several secrets can have different passwords.
                if (password is not None and len(wanted) == 1) or not sys.stdin.isatty():
                    raise
                secret = steg.reveal(source, _ask(f"Password for {where or 'this file: '}"), bits)
            _show(args, secret, where)
        except FileExistsError as e:
            if len(wanted) == 1:
                raise
            print(f"ds2p: {where}{e.filename} already exists (use --force to overwrite)", file=sys.stderr)
            failed = True
        except Ds2pError as e:
            if len(wanted) == 1:
                raise
            print(f"ds2p: {where}{e}", file=sys.stderr)  # the others may still work
            failed = True
    return int(failed)


def _show(args, secret, where):
    """Print a revealed text or save a revealed file."""
    output = args.output
    if output is None:
        if not secret.name:
            text = secret.data.decode(errors="replace")
            # Hidden text may come from anyone: keep it from controlling the terminal.
            print(where + "".join(c if c.isprintable() or c in "\n\t" else "\ufffd" for c in text))
            return
        name = _safe_name(secret.name)
        if name is None:
            raise Ds2pError("the hidden file has an unsafe name; give an output name")
        output = args.input.with_name(name)
    _write(output, secret.data, args.force)
    print(f"{where}{args.input} -> {output} ({len(secret.data):,} bytes)")


def _safe_name(name):
    """Return a name from someone else without folders, or None if it is unsafe."""
    name = name.replace("\\", "/").rsplit("/", 1)[-1]
    return None if name in ("", ".", "..") or not name.isprintable() or ":" in name else name


def _time(seconds):
    minutes, seconds = divmod(round(seconds), 60)
    hours, minutes = divmod(minutes, 60)
    return f"{hours}:{minutes:02}:{seconds:02}" if hours else f"{minutes}:{seconds:02}"


def _status(text, end=""):
    if sys.stderr.isatty():
        print(f"\r{text:<70}", end=end, file=sys.stderr, flush=True)


def _send(args):
    sender = air.AirSender(args.input.read_bytes(), args.input.name, air.ROBUST if args.robust else air.FAST)
    if args.save:
        # A quarter more than needed, in case something gets lost.
        count = sender.packets + sender.packets // 4 + 2
        samples = np.concatenate([*islice(sender, count), np.zeros(air.RATE // 2, "<i2")])
        _write(args.save, sounds.build(samples.tobytes(), "int", 1, air.RATE, 2), args.force)
        print(f"{args.input} -> {args.save} ({_time(len(samples) / air.RATE)})")
        return 0
    print(f"Sending {args.input}, which takes at least {_time(sender.seconds)}. "
          "Press Ctrl+C when it has arrived.")

    def pieces():
        for number, piece in enumerate(sender):
            if number < sender.packets:
                _status(f"{number} of {sender.packets} parts")
            else:
                _status("everything was sent once, now recovery data")
            yield piece

    try:
        live.play(pieces(), args.device)
    except KeyboardInterrupt:
        _status("stopped", "\n")
    return 0


def _listen(args):
    if args.output and args.output.exists() and not args.force:
        raise FileExistsError(17, "exists", str(args.output))
    receiver = air.AirReceiver()
    if args.recording:
        pieces = [*_samples(args.recording.read_bytes()), np.zeros(air.RATE)]
    else:
        pieces = live.record(args.device)
        print("Listening. Press Ctrl+C to stop.")
    try:
        for piece in pieces:
            files = receiver.add(piece)
            if receiver.progress:
                _status("{} of {} parts".format(*receiver.progress))
            if files:
                break
        else:
            _status("")
            if receiver.progress:
                raise Ds2pError("the recording is not complete: it has {} of {} parts".format(*receiver.progress))
            raise Ds2pError("there is no file in this recording")
    except KeyboardInterrupt:
        _status("stopped", "\n")
        return 1
    _status("", "\r")
    file = files[0]
    output = args.output
    if output is None:
        output = name = Path(_safe_name(file.name) or "received.bin")
        number = 0
        # Receiving takes long, so do not fail because of the name.
        while output.exists() and not args.force:
            number += 1
            output = name.with_name(f"{name.stem} ({number}){name.suffix}")
    _write(output, file.data, args.force)
    print(f"{output} has arrived ({len(file.data):,} bytes)")
    return 0


def _samples(recording):
    """Yield the sound of a file in pieces, mono and at the rate of the receiver."""
    data = sounds.to_wav(recording)
    info = wav.parse(data)
    if info.kind == "float":
        samples = np.frombuffer(data[info.start : info.end], f"<f{info.sample_bytes}") * 32767.0
    else:
        samples = sounds.integers(data[info.start : info.end], info.sample_bytes)
        samples = samples / 2.0 ** (8 * info.sample_bytes - 16)
    samples = samples.reshape(-1, info.channels).mean(axis=1)
    if info.rate != air.RATE:
        places = np.arange(int(len(samples) * air.RATE / info.rate)) * info.rate / air.RATE
        samples = np.interp(places, np.arange(len(samples)), samples)
    for start in range(0, len(samples), air.RATE):
        yield samples[start : start + air.RATE]


def _write(path, data, force):
    with open(path, "wb" if force else "xb") as f:
        f.write(data)
