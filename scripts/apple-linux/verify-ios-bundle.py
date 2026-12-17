"""Structurally verify a Linux-built PassVault iOS bundle (no Apple host tools needed).

    python3 -I scripts/apple-linux/verify-ios-bundle.py simulator|device|store-simulator PATH/PassVault.app

Checks the bundle identity and versions against the Xcode project settings (or the store
release overrides in ios_settings.py), that the main executable is a real arm64 Mach-O for
the expected platform (iOS Simulator for x86sim, iPhoneOS for device), the iOS deployment
floor, and the compiled resources.
Prints a JSON summary.
"""
import json
import plistlib
import struct
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ios_settings import _REQUIRED_DT_KEYS, settings  # noqa: E402

LC_BUILD_VERSION = 0x32
LC_VERSION_MIN_IPHONEOS = 0x25
LC_LOAD_DYLIB = 0xC
LC_LOAD_WEAK_DYLIB = 0x80000018
PLATFORMS = {2: "ios", 7: "iossimulator"}
CPU_ARM64 = 0x0100000C


def need(condition, message):
    if not condition:
        sys.exit(f"bundle verification failed: {message}")


def version(value):
    return f"{value >> 16}.{(value >> 8) & 0xFF}.{value & 0xFF}"


def macho(path):
    data = path.read_bytes()
    need(len(data) > 32, f"{path.name} is not a Mach-O file")
    magic, cpu, _sub, filetype, ncmds, _size, _flags, _reserved = struct.unpack_from("<IiiIIIII", data, 0)
    need(magic == 0xFEEDFACF, f"{path.name} is not a thin 64-bit Mach-O")
    need(cpu == CPU_ARM64, f"{path.name} is not arm64")
    offset = 32
    platform = minos = None
    dylibs = []
    for _ in range(ncmds):
        cmd, cmdsize = struct.unpack_from("<II", data, offset)
        if cmd == LC_BUILD_VERSION:
            platform, minos, _sdk = struct.unpack_from("<III", data, offset + 8)
        elif cmd == LC_VERSION_MIN_IPHONEOS and platform is None:
            platform, minos = 2, struct.unpack_from("<I", data, offset + 8)[0]
        elif cmd in (LC_LOAD_DYLIB, LC_LOAD_WEAK_DYLIB):
            name_offset = struct.unpack_from("<I", data, offset + 8)[0]
            raw = data[offset + name_offset:offset + cmdsize]
            dylibs.append(raw.split(b"\0", 1)[0].decode())
        offset += cmdsize
    return {"filetype": filetype, "platform": PLATFORMS.get(platform, str(platform)),
            "minos": version(minos) if minos else None, "dylibs": dylibs}


def main():
    kind, raw_path = sys.argv[1:]
    need(kind in ("simulator", "device", "device-debug", "store-simulator"),
         "kind must be simulator, device, device-debug or store-simulator")
    bundle = Path(raw_path)
    need(bundle.is_dir() and bundle.name == "PassVault.app", "expected PassVault.app")
    expected = settings({"simulator": "debug", "device": "release"}.get(kind, kind))
    floor = expected["floor"]
    simulator = kind not in ("device", "device-debug")
    info = plistlib.loads((bundle / "Info.plist").read_bytes())
    expected_id = expected["bundle_id"]
    need(info.get("CFBundleIdentifier") == expected_id, f"CFBundleIdentifier {info.get('CFBundleIdentifier')}")
    need(info.get("CFBundleExecutable") == "PassVault", "CFBundleExecutable")
    need(info.get("CFBundleShortVersionString") == expected["marketing"], "marketing version")
    need(info.get("CFBundleVersion") == expected["build"], "build version")
    need(info.get("MinimumOSVersion") == floor, f"MinimumOSVersion {info.get('MinimumOSVersion')} != {floor}")
    expected_platform = "iPhoneSimulator" if simulator else "iPhoneOS"
    need(expected_platform in info.get("CFBundleSupportedPlatforms", []), "CFBundleSupportedPlatforms")
    need(info.get("UILaunchStoryboardName"), "UILaunchStoryboardName")
    if kind not in ("simulator", "device-debug"):
        need(info.get("ITSAppUsesNonExemptEncryption") is expected["non_exempt_encryption"],
             "ITSAppUsesNonExemptEncryption does not match the approved export compliance")
    dt_summary = {}
    if kind in ("device", "device-debug"):
        for dt_key in _REQUIRED_DT_KEYS:
            dt_val = info.get(dt_key)
            need(isinstance(dt_val, str) and bool(dt_val.strip()),
                 f"missing required App Store Info.plist key {dt_key}")
            dt_summary[dt_key] = dt_val
        need(info.get("DTPlatformName") == "iphoneos",
             f"DTPlatformName {info.get('DTPlatformName')} != iphoneos")
    executable = macho(bundle / "PassVault")
    need(executable["filetype"] == 2, "main executable is not MH_EXECUTE")
    need(executable["platform"] == ("iossimulator" if simulator else "ios"),
         f"executable platform {executable['platform']}")
    need(executable["minos"] and executable["minos"].rstrip(".0") == floor.rstrip(".0"),
         f"executable minos {executable['minos']} != {floor}")
    need(not any("PassVaultShared" in d for d in executable["dylibs"]),
         "PassVaultShared must be linked statically")
    need(not (bundle / "Frameworks/PassVaultShared.framework").exists(), "unexpected dynamic PassVaultShared")
    need((bundle / "Assets.car").is_file(), "compiled asset catalog missing")
    need(any(bundle.glob("*.storyboardc")), "compiled launch storyboard missing")
    need((bundle / "PrivacyInfo.xcprivacy").is_file(), "privacy manifest missing")
    for lproj in ("en.lproj", "ar.lproj"):
        need((bundle / lproj).is_dir(), f"{lproj} missing")
    compose = list(bundle.rglob("composeResources"))
    need(compose, "Compose resources missing")
    swift_dylibs = sorted(p.name for p in (bundle / "Frameworks").glob("libswift*.dylib")) \
        if (bundle / "Frameworks").is_dir() else []
    print(json.dumps({"kind": kind, "bundle_id": info["CFBundleIdentifier"],
                      "version": info["CFBundleShortVersionString"], "build": info["CFBundleVersion"],
                      "toolchain": dt_summary,
                      "executable": executable, "embedded_swift_dylibs": swift_dylibs}, indent=2))


if __name__ == "__main__":
    main()
