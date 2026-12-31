import argparse
import sys
from pathlib import Path

from .codec import ChecksumError, decode, encode
from .errors import Ds2pError, NoSoundError
from .photo import DEFAULT_RATE, is_flac, restore_photo, sonify
from .wav import is_wav


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        prog="ds2p", description="Convert sound to pictures and back."
    )
    commands = parser.add_subparsers(dest="command", required=True)
    enc = commands.add_parser("encode", help="WAV -> DNG")
    dec = commands.add_parser("decode", help="file made by ds2p -> the original WAV or DNG")
    son = commands.add_parser("sonify", help="any DNG photo -> WAV or FLAC, one sample per pixel")
    son.add_argument("--sound-only", action="store_true",
                     help="leave the photo out of the sound; it cannot be decoded")
    for sub, suffix in ((enc, ".dng"), (dec, None), (son, ".wav")):
        sub.add_argument("input", type=Path)
        sub.add_argument("output", type=Path, nargs="?",
                         help=f"default: input name with {suffix or '.wav or .dng'}")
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
    args = parser.parse_args(argv)

    output = args.output
    try:
        source = args.input.read_bytes()
        if args.command == "encode":
            result = encode(source, args.width)
        elif args.command == "sonify":
            flac = args.flac or (output is not None and output.suffix.lower() == ".flac")
            result = sonify(source, args.rate, keep_photo=not args.sound_only,
                             flac=flac, mono=args.mono)
            args.suffix = ".flac" if flac else ".wav"
        elif is_wav(source) or is_flac(source):
            result = restore_photo(source, verify=not args.no_verify)
            args.suffix = ".dng"
        else:
            result = decode(source, verify=not args.no_verify)
            args.suffix = ".wav"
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
