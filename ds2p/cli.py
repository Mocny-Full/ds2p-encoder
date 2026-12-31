import argparse
import sys
from pathlib import Path

from .codec import ChecksumError, decode, encode
from .errors import Ds2pError, NoSoundError
from .photo import DEFAULT_RATE, sonify


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        prog="ds2p", description="Store WAV sound losslessly as a DNG picture."
    )
    commands = parser.add_subparsers(dest="command", required=True)
    enc = commands.add_parser("encode", help="WAV -> DNG")
    dec = commands.add_parser("decode", help="DNG made by ds2p -> original WAV")
    son = commands.add_parser("sonify", help="any DNG photo -> WAV, one sample per pixel")
    for sub, suffix in ((enc, ".dng"), (dec, ".wav"), (son, ".wav")):
        sub.add_argument("input", type=Path)
        sub.add_argument("output", type=Path, nargs="?",
                         help=f"default: input name with {suffix}")
        sub.add_argument("-f", "--force", action="store_true",
                         help="overwrite an existing output file")
        sub.set_defaults(suffix=suffix)
    enc.add_argument("--width", type=int, help="picture width in pixels")
    dec.add_argument("--no-verify", action="store_true",
                     help="decode even if the picture was edited")
    son.add_argument("--rate", type=int, default=DEFAULT_RATE,
                     help="sample rate in Hz; lower is slower and deeper (default: %(default)s)")
    args = parser.parse_args(argv)

    output = args.output or args.input.with_suffix(args.suffix)
    try:
        source = args.input.read_bytes()
        if args.command == "encode":
            result = encode(source, args.width)
        elif args.command == "sonify":
            result = sonify(source, args.rate)
        else:
            result = decode(source, verify=not args.no_verify)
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
