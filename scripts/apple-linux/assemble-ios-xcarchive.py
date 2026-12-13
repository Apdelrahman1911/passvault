"""Assemble an Xcode-format PassVault.xcarchive from the rcodesign-signed IPA on Linux.

    python3 -I scripts/apple-linux/assemble-ios-xcarchive.py SIGNED.ipa DSYM.zip|- OUT.xcarchive \
        --team TEAMID [--signing-identity "Apple Distribution: Name (TEAMID)"]

The archive has the layout `xcodebuild archive` writes (ArchiveVersion 2): Info.plist with
ApplicationProperties, Products/Applications/PassVault.app (the exact signed bundle from the
IPA) and dSYMs/PassVault.app.dSYM. It keeps the iOS provenance receipt (ipa, xcarchive,
link-map) and verify-ios-exported-artifact.sh unchanged on the Linux store job, and it
retains the debug symbols that the stripped App Store binary no longer carries.
"""
import argparse
import datetime
import plistlib
import stat
import sys
import zipfile
from pathlib import Path, PurePosixPath


def extract(archive_path, prefix, destination):
    """Extract entries under PREFIX (a POSIX path) into DESTINATION, refusing unsafe entries."""
    found = False
    with zipfile.ZipFile(archive_path) as archive:
        for entry in archive.infolist():
            name = PurePosixPath(entry.filename)
            mode = entry.external_attr >> 16
            if name.is_absolute() or ".." in name.parts or "\\" in entry.filename or stat.S_ISLNK(mode):
                sys.exit(f"Unsafe archive entry: {entry.filename!r}")
            if name.parts[:len(prefix.parts)] != prefix.parts:
                continue
            found = True
            relative = name.parts[len(prefix.parts):]
            target = destination.joinpath(*relative) if relative else destination
            if entry.is_dir():
                target.mkdir(parents=True, exist_ok=True)
                continue
            target.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(entry) as reader, open(target, "xb") as writer:
                while chunk := reader.read(1 << 20):
                    writer.write(chunk)
            target.chmod(0o755 if mode & 0o111 else 0o644)
    if not found:
        sys.exit(f"{archive_path} has no {prefix}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("ipa", type=Path)
    parser.add_argument("dsym")
    parser.add_argument("out", type=Path)
    parser.add_argument("--team", required=True)
    parser.add_argument("--signing-identity", default="")
    args = parser.parse_args()
    if args.out.exists() or args.out.is_symlink() or args.out.name != "PassVault.xcarchive":
        sys.exit("The output must be a new PassVault.xcarchive path")
    app = args.out / "Products/Applications/PassVault.app"
    app.mkdir(parents=True)
    extract(args.ipa, PurePosixPath("Payload/PassVault.app"), app)
    if args.dsym != "-":
        dsyms = args.out / "dSYMs/PassVault.app.dSYM"
        dsyms.mkdir(parents=True)
        extract(Path(args.dsym), PurePosixPath("PassVault.app.dSYM"), dsyms)
    info = plistlib.loads((app / "Info.plist").read_bytes())
    properties = {
        "ApplicationPath": "Applications/PassVault.app",
        "Architectures": ["arm64"],
        "CFBundleIdentifier": info["CFBundleIdentifier"],
        "CFBundleShortVersionString": info["CFBundleShortVersionString"],
        "CFBundleVersion": info["CFBundleVersion"],
        "Team": args.team,
    }
    if args.signing_identity:
        properties["SigningIdentity"] = args.signing_identity
    (args.out / "Info.plist").write_bytes(plistlib.dumps({
        "ApplicationProperties": properties,
        "ArchiveVersion": 2,
        "CreationDate": datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0, tzinfo=None),
        "Name": "PassVault",
        "SchemeName": "PassVault",
    }))
    print(f"Assembled {args.out} ({properties['CFBundleShortVersionString']} "
          f"({properties['CFBundleVersion']}), dSYM {'present' if args.dsym != '-' else 'absent'}).")


if __name__ == "__main__":
    main()
