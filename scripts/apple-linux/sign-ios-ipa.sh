#!/usr/bin/env bash
# Sign the Linux-built PassVault IPA for App Store Connect with rcodesign.
#
#   IOS_SIGNING_DIR=... TEAM_ID=... BUNDLE_ID=... IOS_SIGNING_SHA1=... \
#     scripts/apple-linux/sign-ios-ipa.sh UNSIGNED.ipa PROFILE.mobileprovision OUT.ipa
#
# Replaces `xcodebuild archive` + `-exportArchive` (method app-store-connect, manual
# signing) on macOS. IOS_SIGNING_DIR is the output of stage-apple-signing-identity.sh
# (the Apple Distribution PKCS#12 and its password file). The App Store profile is embedded
# as embedded.mobileprovision, the entitlements come from ios-signing-entitlements.py (the
# reviewed set, constrained by the profile), and the main executable is the only code that
# receives them. iOS distribution signatures carry no secure timestamp, as with Xcode.
# The signed bundle is checked with rcodesign verify and verify-macos-signature.py
# (certificate pinned by SHA-1, Apple team) before it is zipped to OUT.ipa.
set -euo pipefail
if [[ $# -ne 3 ]]; then
    echo "Usage: $0 <unsigned-ipa> <provisioning-profile> <out-ipa>" >&2
    exit 2
fi
unsigned_ipa="$1"
profile="$2"
out_ipa="$3"
repository_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
: "${IOS_SIGNING_DIR:?}" "${TEAM_ID:?}" "${BUNDLE_ID:?}" "${IOS_SIGNING_SHA1:?}"
for input in "$unsigned_ipa" "$profile" "$IOS_SIGNING_DIR/identity.p12" "$IOS_SIGNING_DIR/p12-password"; do
    if [[ ! -f "$input" || -L "$input" ]]; then
        echo "A required iOS signing input is missing or unsafe." >&2
        exit 1
    fi
done
if [[ -e "$out_ipa" || -L "$out_ipa" ]]; then
    echo "Refusing to overwrite an existing signed IPA." >&2
    exit 1
fi
command -v rcodesign >/dev/null || { echo "rcodesign is required." >&2; exit 1; }

work="$(mktemp -d "${TMPDIR:-/tmp}/passvault-ios-sign.XXXXXX")"
chmod 700 "$work"
cleanup() {
    if [[ "$work" == "${TMPDIR:-/tmp}"/passvault-ios-sign.* && -d "$work" ]]; then
        rm -rf -- "$work"
    fi
}
trap cleanup EXIT

# Extract without following or creating links, absolute paths or parent traversal.
python3 -I - "$unsigned_ipa" "$work/ipa" <<'PY'
import stat
import sys
import zipfile
from pathlib import Path, PurePosixPath

source, target = sys.argv[1], Path(sys.argv[2])
target.mkdir(mode=0o700)
with zipfile.ZipFile(source) as archive:
    for entry in archive.infolist():
        name = PurePosixPath(entry.filename)
        mode = entry.external_attr >> 16
        if (name.is_absolute() or ".." in name.parts or not name.parts or
                name.parts[0] != "Payload" or stat.S_ISLNK(mode) or "\\" in entry.filename):
            sys.exit(f"Unsafe IPA entry: {entry.filename!r}")
        destination = target.joinpath(*name.parts)
        if entry.is_dir():
            destination.mkdir(parents=True, exist_ok=True)
            continue
        destination.parent.mkdir(parents=True, exist_ok=True)
        with archive.open(entry) as reader, open(destination, "xb") as writer:
            while chunk := reader.read(1 << 20):
                writer.write(chunk)
        destination.chmod(0o755 if mode & 0o111 else 0o644)
PY
mapfile -t apps < <(find "$work/ipa/Payload" -mindepth 1 -maxdepth 1 -type d -name '*.app')
if [[ ${#apps[@]} -ne 1 || "$(basename "${apps[0]}")" != PassVault.app ]]; then
    echo "The IPA must contain exactly Payload/PassVault.app." >&2
    exit 1
fi
app="${apps[0]}"

openssl cms -verify -noverify -inform DER -in "$profile" -out "$work/profile.plist" 2>/dev/null
python3 -I "$repository_root/scripts/apple-linux/ios-signing-entitlements.py" \
    "$repository_root/iosApp/iosApp/iosApp.entitlements" "$work/profile.plist" \
    "$TEAM_ID" "$BUNDLE_ID" "$work/entitlements.plist"
install -m 644 "$profile" "$app/embedded.mobileprovision"

rcodesign sign \
    --p12-file "$IOS_SIGNING_DIR/identity.p12" \
    --p12-password-file "$IOS_SIGNING_DIR/p12-password" \
    --timestamp-url none \
    --team-name "$TEAM_ID" \
    --entitlements-xml-file "PassVault:$work/entitlements.plist" \
    "$app"

python3 -I "$repository_root/scripts/apple-linux/verify-macos-signature.py" \
    --certificate-sha1 "$IOS_SIGNING_SHA1" --team "$TEAM_ID" \
    --tree "$app" --report "$work/signature-report.json"
python3 -I - "$work/signature-report.json" <<'PY' | while IFS= read -r -d '' code; do
import json
import sys

for path in sorted({entry["path"] for entry in json.load(open(sys.argv[1]))["macho"]}):
    sys.stdout.write(path + "\0")
PY
    rcodesign verify "$code" >/dev/null
done

out_dir="$(cd "$(dirname "$out_ipa")" && pwd)"
(cd "$work/ipa" && zip -qr -X "$out_dir/$(basename "$out_ipa")" Payload)
echo "Signed $(basename "$out_ipa") for $BUNDLE_ID (team $TEAM_ID)."
