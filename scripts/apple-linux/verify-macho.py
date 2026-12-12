"""Structural Mach-O checks for macOS artifacts built or packaged on Linux.

    python3 -I verify-macho.py --arch arm64|x64 --platform macos --max-minos 11.0
        [--require-signature] [--dylib FILE ... [--install-name NAME]] [--tree DIR ...]
        [--report JSON]

--dylib files must be 64-bit Mach-O dylibs (MH_DYLIB). --tree walks a directory, such as
PassVault.app, and checks every Mach-O file it finds. Each slice for the requested
architecture must target macOS (LC_BUILD_VERSION platform 1 or LC_VERSION_MIN_MACOSX) with a
minimum OS no newer than --max-minos. With --require-signature, every file must also carry
LC_CODE_SIGNATURE.
"""
import argparse
import json
import os
import struct
import sys
from pathlib import Path

CPU = {"arm64": 0x0100000C, "x64": 0x01000007}
MH_MAGIC_64 = 0xFEEDFACF
FAT_MAGIC = 0xCAFEBABE
FAT_MAGIC_64 = 0xCAFEBABF
FILETYPES = {0x2: "execute", 0x6: "dylib", 0x8: "bundle"}
LC_CODE_SIGNATURE = 0x1D
LC_VERSION_MIN_MACOSX = 0x24
LC_BUILD_VERSION = 0x32
LC_ID_DYLIB = 0xD
PLATFORM_MACOS = 1


class Failure(Exception):
    pass


def version(value):
    return (value >> 16, (value >> 8) & 0xFF, value & 0xFF)


def parse_version(text):
    parts = [int(part) for part in text.split(".")]
    return tuple((parts + [0, 0])[:3])


def slices(data):
    """Yield (cputype, offset) for each Mach-O slice."""
    magic_be = struct.unpack_from(">I", data, 0)[0]
    if magic_be in (FAT_MAGIC, FAT_MAGIC_64):
        count = struct.unpack_from(">I", data, 4)[0]
        wide = magic_be == FAT_MAGIC_64
        for index in range(count):
            if wide:
                cpu, _sub, offset, _size, _align, _res = struct.unpack_from(">iiQQII", data, 8 + index * 32)
            else:
                cpu, _sub, offset, _size, _align = struct.unpack_from(">iiIII", data, 8 + index * 20)
            yield cpu & 0xFFFFFFFF, offset
    elif struct.unpack_from("<I", data, 0)[0] == MH_MAGIC_64:
        yield struct.unpack_from("<i", data, 4)[0] & 0xFFFFFFFF, 0
    else:
        raise Failure("not a 64-bit Mach-O file")


def inspect(data, offset):
    magic, cpu, _sub, filetype, ncmds, _size, _flags, _res = struct.unpack_from("<IiiIIIII", data, offset)
    if magic != MH_MAGIC_64:
        raise Failure("slice is not a 64-bit Mach-O image")
    platform = minos = install_name = None
    signed = False
    cursor = offset + 32
    for _ in range(ncmds):
        cmd, size = struct.unpack_from("<II", data, cursor)
        if cmd == LC_BUILD_VERSION:
            platform, raw = struct.unpack_from("<II", data, cursor + 8)
            minos = version(raw)
        elif cmd == LC_VERSION_MIN_MACOSX:
            platform, minos = PLATFORM_MACOS, version(struct.unpack_from("<I", data, cursor + 8)[0])
        elif cmd == LC_CODE_SIGNATURE:
            signed = True
        elif cmd == LC_ID_DYLIB:
            name_offset = struct.unpack_from("<I", data, cursor + 8)[0]
            raw_name = data[cursor + name_offset:cursor + size]
            install_name = raw_name.split(b"\0", 1)[0].decode()
        if size < 8:
            raise Failure("corrupt load command")
        cursor += size
    return {"filetype": FILETYPES.get(filetype, hex(filetype)), "platform": platform,
            "minos": ".".join(map(str, minos)) if minos else None, "signed": signed,
            "install_name": install_name}


def check(path, args, expect_type=None):
    data = path.read_bytes()
    found = dict(slices(data))
    cpu = CPU[args.arch]
    if cpu not in found:
        raise Failure(f"{path}: no {args.arch} slice")
    info = inspect(data, found[cpu])
    if expect_type and info["filetype"] != expect_type:
        raise Failure(f"{path}: expected {expect_type}, found {info['filetype']}")
    if info["platform"] != PLATFORM_MACOS:
        raise Failure(f"{path}: platform {info['platform']} is not macOS")
    if parse_version(info["minos"]) > parse_version(args.max_minos):
        raise Failure(f"{path}: minimum macOS {info['minos']} is newer than {args.max_minos}")
    if args.require_signature and not info["signed"]:
        raise Failure(f"{path}: missing LC_CODE_SIGNATURE")
    if expect_type == "dylib" and args.install_name and info["install_name"] != args.install_name:
        raise Failure(f"{path}: unexpected install name {info['install_name']}")
    return info


def is_macho(path):
    try:
        with path.open("rb") as handle:
            head = handle.read(4)
    except OSError:
        return False
    return len(head) == 4 and (struct.unpack("<I", head)[0] == MH_MAGIC_64
                               or struct.unpack(">I", head)[0] in (FAT_MAGIC, FAT_MAGIC_64))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--arch", choices=sorted(CPU), required=True)
    parser.add_argument("--platform", choices=["macos"], required=True)
    parser.add_argument("--max-minos", required=True)
    parser.add_argument("--require-signature", action="store_true")
    parser.add_argument("--dylib", type=Path, action="append", default=[])
    parser.add_argument("--install-name", help="required LC_ID_DYLIB name of every --dylib")
    parser.add_argument("--tree", type=Path, action="append", default=[])
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    report = {}
    try:
        for dylib in args.dylib:
            report[str(dylib)] = check(dylib, args, "dylib")
        for tree in args.tree:
            count = 0
            for root, _dirs, files in os.walk(tree):
                for name in files:
                    path = Path(root, name)
                    if path.is_symlink() or not is_macho(path):
                        continue
                    report[str(path.relative_to(tree.parent))] = check(path, args)
                    count += 1
            if count == 0:
                raise Failure(f"{tree}: no Mach-O files")
    except (Failure, struct.error) as error:
        sys.exit(f"Mach-O verification failed: {error}")
    if args.report:
        args.report.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    print(f"verified {len(report)} Mach-O file(s) for macOS {args.arch} (minos <= {args.max_minos})")


if __name__ == "__main__":
    main()
