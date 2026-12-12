#!/usr/bin/env bash
# Re-sign the receipt-verified macOS candidate app image with the Developer ID identity on a
# Linux runner (docs/APPLE_ON_LINUX_CI.md). rcodesign applies a timestamped Hardened Runtime
# signature to every nested Mach-O, with the production entitlements on the launcher and the
# JIT-only runtime entitlements on the Java runtime, and embeds the validated Developer ID
# provisioning profile. The candidate is never rebuilt. The workflow then writes the UDIF
# disk image with the pinned ios-linux/darwinkit packager and notarizes it
# (scripts/notarize-macos-artifact.sh).

set -euo pipefail

if [[ $# -ne 3 ]]; then
    echo "Usage: $0 <app-image-zip> <output-root> <version>" >&2
    exit 2
fi

archive_path="$1"
output_root="$2"
version="$3"
repository_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

: "${MACOS_IDENTITY:?MACOS_IDENTITY is required}"
: "${MACOS_TEAM_ID:?MACOS_TEAM_ID is required}"
: "${MACOS_ARCHITECTURE:?MACOS_ARCHITECTURE is required}"
: "${MACOS_SIGNING_DIR:?MACOS_SIGNING_DIR is required}"
: "${MACOS_PROVISIONING_PROFILE_PATH:?MACOS_PROVISIONING_PROFILE_PATH is required}"

if [[ ! "$version" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]; then
    echo "Invalid macOS package version: $version" >&2
    exit 2
fi
if [[ ! -f "$archive_path" || -L "$archive_path" ]]; then
    echo "The promoted macOS app-image archive is missing or unsafe." >&2
    exit 1
fi
if [[ ! -f "$MACOS_PROVISIONING_PROFILE_PATH" || -L "$MACOS_PROVISIONING_PROFILE_PATH" ]]; then
    echo "The validated macOS provisioning profile is missing or unsafe." >&2
    exit 1
fi
for signing_input in identity.p12 p12-password; do
    if [[ ! -f "$MACOS_SIGNING_DIR/$signing_input" || -L "$MACOS_SIGNING_DIR/$signing_input" ]]; then
        echo "The staged Developer ID signing identity is missing or unsafe." >&2
        exit 1
    fi
done
for command_name in find python3 readlink rcodesign; do
    command -v "$command_name" >/dev/null 2>&1 || {
        echo "$command_name is required for promoted macOS packaging." >&2
        exit 1
    }
done

if [[ -L "$output_root" || ( -e "$output_root" && ! -d "$output_root" ) ]]; then
    echo "The macOS package output root is unsafe." >&2
    exit 1
fi
mkdir -p "$output_root"
if find "$output_root" -mindepth 1 -print -quit | grep -q .; then
    echo "The macOS package output root must be empty." >&2
    exit 1
fi
app_root="$output_root/app"
mkdir "$app_root"

python3 - "$archive_path" <<'PYTHON'
import pathlib
import posixpath
import stat
import sys
import zipfile

archive = pathlib.Path(sys.argv[1])
with zipfile.ZipFile(archive) as zipped:
    entries = zipped.infolist()
    if not entries or len(entries) > 50_000:
        raise SystemExit("The promoted macOS app-image archive has an invalid entry count.")
    seen = set()
    symlinks = set()
    expanded = 0
    for entry in entries:
        name = entry.filename
        if not name or "\\" in name or "\x00" in name or name.startswith("/"):
            raise SystemExit("The promoted macOS app-image archive contains an unsafe path.")
        parts = pathlib.PurePosixPath(name.rstrip("/")).parts
        if not parts or parts[0] not in {"PassVault.app", "__MACOSX"}:
            raise SystemExit("The promoted macOS app-image archive has an unexpected root.")
        if any(part in {"", ".", ".."} for part in parts):
            raise SystemExit("The promoted macOS app-image archive contains a traversal path.")
        normalized = "/".join(parts)
        comparison_name = normalized.casefold()
        if comparison_name in seen:
            raise SystemExit("The promoted macOS app-image archive contains a duplicate path.")
        seen.add(comparison_name)
        expanded += entry.file_size
        if entry.file_size < 0 or entry.file_size > 2 * 1024**3 or expanded > 4 * 1024**3:
            raise SystemExit("The promoted macOS app-image archive is too large when expanded.")
        mode = (entry.external_attr >> 16) & 0o170000
        if mode not in {0, stat.S_IFREG, stat.S_IFDIR, stat.S_IFLNK}:
            raise SystemExit("The promoted macOS app-image archive contains a special entry.")
        if mode == stat.S_IFLNK:
            if parts[0] != "PassVault.app" or entry.file_size > 4096:
                raise SystemExit("The promoted macOS app-image archive contains an unsafe symbolic link.")
            try:
                target = zipped.read(entry).decode("utf-8")
            except (UnicodeDecodeError, RuntimeError):
                raise SystemExit("The promoted macOS app-image archive contains an invalid symbolic link.")
            if not target or target.startswith("/") or "\\" in target or "\x00" in target:
                raise SystemExit("The promoted macOS app-image archive contains an unsafe symbolic link.")
            resolved = posixpath.normpath(posixpath.join(posixpath.dirname(normalized), target))
            if resolved != "PassVault.app" and not resolved.startswith("PassVault.app/"):
                raise SystemExit("The promoted macOS app-image archive contains an escaping symbolic link.")
            symlinks.add(normalized)
    for normalized in (entry.filename.rstrip("/") for entry in entries):
        if any(normalized.startswith(link + "/") for link in symlinks):
            raise SystemExit("The promoted macOS app-image archive contains content beneath a symbolic link.")
PYTHON

# Restore the validated archive with its symbolic links and executable bits (ditto -x -k).
python3 -I - "$archive_path" "$app_root" <<'PYTHON'
import os
import pathlib
import stat
import sys
import zipfile

archive, destination = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
with zipfile.ZipFile(archive) as zipped:
    for entry in zipped.infolist():
        parts = pathlib.PurePosixPath(entry.filename.rstrip("/")).parts
        if parts[0] == "__MACOSX":
            continue
        target = destination.joinpath(*parts)
        mode = (entry.external_attr >> 16) & 0o170000
        permissions = (entry.external_attr >> 16) & 0o777
        if entry.is_dir() or mode == stat.S_IFDIR:
            target.mkdir(parents=True, exist_ok=True)
        elif mode == stat.S_IFLNK:
            target.parent.mkdir(parents=True, exist_ok=True)
            os.symlink(zipped.read(entry).decode("utf-8"), target)
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            with zipped.open(entry) as source, open(target, "xb") as sink:
                while chunk := source.read(1 << 20):
                    sink.write(chunk)
            os.chmod(target, (permissions or 0o644) & 0o755)
PYTHON
app_path="$app_root/PassVault.app"
top_level_count="$(find "$app_root" -mindepth 1 -maxdepth 1 -print | wc -l | tr -d ' ')"
if [[ "$top_level_count" != 1 || ! -d "$app_path" || -L "$app_path" ]]; then
    echo "The restored macOS app image has an unexpected shape." >&2
    exit 1
fi
special_entry="$(find "$app_path" ! -type f ! -type d ! -type l -print -quit)"
if [[ -n "$special_entry" ]]; then
    echo "The restored macOS app contains a special filesystem entry." >&2
    exit 1
fi
while IFS= read -r -d '' symlink_path; do
    symlink_target="$(readlink "$symlink_path")"
    if [[ -z "$symlink_target" || "$symlink_target" == /* ]] ||
       ! APP_ROOT="$app_path" SYMLINK_PATH="$symlink_path" python3 - <<'PYTHON'
import os
import pathlib

root = pathlib.Path(os.environ["APP_ROOT"]).resolve(strict=True)
target = pathlib.Path(os.environ["SYMLINK_PATH"]).resolve(strict=True)
try:
    target.relative_to(root)
except ValueError:
    raise SystemExit(1)
PYTHON
    then
        echo "The restored macOS app contains an escaping or broken symbolic link." >&2
        exit 1
    fi
done < <(find "$app_path" -type l -print0)

plist_get=(python3 -I "$repository_root/scripts/apple-linux/plist-get.py")
bundle_id="$("${plist_get[@]}" "$app_path/Contents/Info.plist" CFBundleIdentifier)"
bundle_version="$("${plist_get[@]}" "$app_path/Contents/Info.plist" CFBundleShortVersionString)"
if [[ "$bundle_id" != com.passvault.desktop || "$bundle_version" != "$version" ]]; then
    echo "The promoted macOS app identity or version is invalid." >&2
    exit 1
fi
profile_destination="$app_path/Contents/embedded.provisionprofile"
if [[ -e "$profile_destination" || -L "$profile_destination" ]]; then
    echo "The unsigned candidate app unexpectedly contains a provisioning profile." >&2
    exit 1
fi
install -m 0644 "$MACOS_PROVISIONING_PROFILE_PATH" "$profile_destination"

app_entitlements="$repository_root/app-desktop/resources/macos/PassVault.entitlements"
runtime_entitlements="$repository_root/app-desktop/resources/macos/PassVault.runtime.entitlements"
for entitlements in "$app_entitlements" "$runtime_entitlements"; do
    if [[ ! -f "$entitlements" || -L "$entitlements" ]]; then
        echo "A required macOS entitlement file is missing or unsafe: $entitlements" >&2
        exit 1
    fi
done

# One pass signs every nested Mach-O (including the biometric bridge, which the runtime
# loader then accepts by its Developer ID signature), the Java runtime bundle and the app.
# rcodesign applies unscoped settings to the main executable only and carries nested
# entitlements forward, so every nested Mach-O gets the Hardened Runtime and the JIT-only
# runtime entitlements by path.
nested_output=$(python3 -I "$repository_root/scripts/apple-linux/macos-nested-signing-flags.py" \
    "$app_path" "$runtime_entitlements")
mapfile -t nested_flags <<<"$nested_output"
[[ -n "$nested_output" ]] || { echo "No nested Mach-O files found in $app_path" >&2; exit 1; }
# rcodesign obtains a secure timestamp from Apple's time-stamp server for certificate
# signatures; --for-notarization makes it refuse settings the notary service rejects.
rcodesign sign \
    --p12-file "$MACOS_SIGNING_DIR/identity.p12" \
    --p12-password-file "$MACOS_SIGNING_DIR/p12-password" \
    --team-name "$MACOS_TEAM_ID" \
    --for-notarization \
    --code-signature-flags runtime \
    --code-signature-flags "Contents/runtime:runtime" \
    "${nested_flags[@]}" \
    --entitlements-xml-file "Contents/MacOS/PassVault:$app_entitlements" \
    --entitlements-xml-file "Contents/runtime:$runtime_entitlements" \
    "$app_path"

"$repository_root/scripts/verify-macos-release-artifact.sh" "$app_path"

echo "Signed the receipt-verified macOS app image without rebuilding it."
