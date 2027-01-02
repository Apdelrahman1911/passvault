"""Print rcodesign path-scoped flags for every nested Mach-O in a macOS app bundle.

    python3 -I macos-nested-signing-flags.py APP ENTITLEMENTS [--no-runtime] [--skip NAME ...]

rcodesign applies unscoped settings to the main executable only and carries a nested
binary's existing entitlements forward unless a path-scoped file replaces them. For each
nested Mach-O (symlinks, the main executable and files named by --skip excluded) this prints,
one argument per line, the Hardened Runtime flag (unless --no-runtime is given for an
ad-hoc unsigned candidate) and ENTITLEMENTS scoped to its bundle-relative path. Temurin
ships jspawnhelper with allow-unsigned-executable-memory, which the notary service and
verify-macos-signature.py reject.
"""
import argparse
import os
import plistlib
import sys

MAGICS = {b"\xcf\xfa\xed\xfe", b"\xce\xfa\xed\xfe", b"\xca\xfe\xba\xbe"}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("app")
    parser.add_argument("entitlements")
    parser.add_argument("--no-runtime", action="store_true")
    parser.add_argument("--skip", action="append", default=[])
    args = parser.parse_args()
    if ":" in args.entitlements or not os.path.isfile(args.entitlements):
        parser.error("ENTITLEMENTS must be an existing file path without ':'")
    with open(os.path.join(args.app, "Contents", "Info.plist"), "rb") as handle:
        main_executable = os.path.join("Contents", "MacOS", plistlib.load(handle)["CFBundleExecutable"])
    for directory, dirs, files in os.walk(args.app):
        dirs.sort()
        for name in sorted(files):
            path = os.path.join(directory, name)
            relative = os.path.relpath(path, args.app)
            if os.path.islink(path) or name in args.skip or relative == main_executable:
                continue
            if ":" in relative:
                raise SystemExit(f"Cannot scope rcodesign settings to a path containing ':': {relative}")
            with open(path, "rb") as handle:
                if handle.read(4) not in MAGICS:
                    continue
            if args.no_runtime:
                # rcodesign preserves existing CodeDirectory flags (such as Temurin's CS_RUNTIME)
                # unless --code-signature-flags is explicitly set; linker-signed overrides
                # preserved flags and is then stripped by rcodesign itself, leaving pure CS_ADHOC.
                print("--code-signature-flags")
                print(f"{relative}:linker-signed")
            else:
                print("--code-signature-flags")
                print(f"{relative}:runtime")
            print("--entitlements-xml-file")
            print(f"{relative}:{args.entitlements}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
