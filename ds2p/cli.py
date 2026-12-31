import argparse
import sys
from pathlib import Path

from .codec import ChecksumError, decode, encode
from .errors import Ds2pError


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        prog="ds2p", description="Store WAV sound losslessly as a DNG picture."
    )
    commands = parser.add_subparsers(dest="command", required=True)
    enc = commands.add_parser("encode", help="WAV -> DNG")
    dec = commands.add_parser("decode", help="DNG -> WAV")
    for sub, suffix in ((enc, ".dng"), (dec, ".wav")):
        sub.add_argument("input", type=Path)
        sub.add_argument("output", type=Path, nargs="?",
                         help=f"default: input name with {suffix}")
        sub.add_argument("-f", "--force", action="store_true",
                         help="overwrite an existing output file")
        sub.set_defaults(suffix=suffix)
    enc.add_argument("--width", type=int, help="picture width in pixels")
    dec.add_argument("--no-verify", action="store_true",
                     help="decode even if the picture was edited")
    args = parser.parse_args(argv)

    output = args.output or args.input.with_suffix(args.suffix)
    try:
        source = args.input.read_bytes()
        if args.command == "encode":
            result = encode(source, args.width)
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
    except (Ds2pError, OSError) as e:
        print(f"ds2p: {e}", file=sys.stderr)
        return 1
    print(f"{args.input} -> {output} ({len(result):,} bytes)")
    return 0
