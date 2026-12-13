"""Verify a Linux-linked Kotlin/Native iOS framework structurally.

    python3 -I scripts/apple-linux/verify-ios-framework.py PATH/PassVaultShared.framework ios|iossimulator

PassVaultShared is a static framework: its binary must be an ar archive whose Mach-O
members are all arm64 objects built for the requested platform with the project's iOS
deployment floor, and the framework must carry its headers and module map.
"""
import json
import plistlib
import re
import struct
import sys
from pathlib import Path

PLATFORMS = {"ios": 2, "iossimulator": 7}


def need(condition, message):
    if not condition:
        sys.exit(f"framework verification failed: {message}")


def members(data):
    need(data[:8] == b"!<arch>\n", "binary is not a static (ar) archive")
    offset = 8
    while offset + 60 <= len(data):
        header = data[offset:offset + 60]
        name = header[:16].decode().strip()
        size = int(header[48:58].decode().strip())
        body = data[offset + 60:offset + 60 + size]
        if name.startswith("#1/"):
            length = int(name[3:])
            name = body[:length].rstrip(b"\0").decode(errors="replace")
            body = body[length:]
        yield name, body
        offset += 60 + size + (size & 1)


def build_version(obj):
    magic, cpu, _sub, _type, ncmds = struct.unpack_from("<IiiII", obj, 0)
    need(magic == 0xFEEDFACF, "member is not a 64-bit Mach-O object")
    need(cpu == 0x0100000C, "member is not arm64")
    offset = 32
    for _ in range(ncmds):
        cmd, size = struct.unpack_from("<II", obj, offset)
        if cmd == 0x32:
            platform, minos = struct.unpack_from("<II", obj, offset + 8)
            return platform, f"{minos >> 16}.{(minos >> 8) & 0xFF}"
        offset += size
    return None, None


def main():
    framework, platform = Path(sys.argv[1]), sys.argv[2]
    need(framework.is_dir() and framework.name == "PassVaultShared.framework", "expected PassVaultShared.framework")
    root = Path(__file__).resolve().parents[2]
    floor, = set(re.findall(r"IPHONEOS_DEPLOYMENT_TARGET = ([0-9.]+);",
                            (root / "iosApp/iosApp.xcodeproj/project.pbxproj").read_text()))
    info = plistlib.loads((framework / "Info.plist").read_bytes())
    need(info.get("CFBundleExecutable") == "PassVaultShared", "CFBundleExecutable")
    need((framework / "Headers/PassVaultShared.h").is_file(), "umbrella header missing")
    need((framework / "Modules/module.modulemap").is_file(), "module map missing")
    objects = platforms = 0
    minimums = set()
    for name, body in members((framework / "PassVaultShared").read_bytes()):
        if body[:4] != b"\xcf\xfa\xed\xfe":
            continue
        objects += 1
        found, minos = build_version(body)
        if found is not None:
            platforms += 1
            need(found == PLATFORMS[platform], f"{name} targets platform {found}")
            minimums.add(minos)
    need(objects > 0 and platforms > 0, "no Mach-O objects with a build version")
    # Kotlin/Native objects carry the project floor; prebuilt dependency objects (the
    # libsodium archive shipped by libsodium-bindings) may declare an older floor.
    key = lambda v: tuple(int(x) for x in v.split("."))
    need(floor in minimums or floor + ".0" in minimums or floor.removesuffix(".0") in minimums,
         f"no object built for the iOS {floor} floor: {sorted(minimums)}")
    need(all(key(v) <= key(floor) for v in minimums), f"an object requires a newer iOS than {floor}")
    print(json.dumps({"framework": framework.name, "platform": platform, "objects": objects,
                      "minimum_os": sorted(minimums), "size": (framework / "PassVaultShared").stat().st_size}))


if __name__ == "__main__":
    main()
