#!/usr/bin/env bash
# Verify a Developer ID signed PassVault.app (and optionally its DMG) on a Linux runner.
#
#   MACOS_IDENTITY=... MACOS_TEAM_ID=... MACOS_ARCHITECTURE=arm64|x64 \
#     scripts/verify-macos-release-artifact.sh <app-path> [dmg-path] [require-stapled]
#
# Linux replacement for the codesign/spctl checks (docs/APPLE_ON_LINUX_CI.md):
# rcodesign verify checks every nested Mach-O signature cryptographically; verify-macos-signature.py
# enforces the signer, Apple team, secure timestamp, Hardened Runtime and forbidden
# entitlements on every nested Mach-O; verify-macho.py checks architecture and minimum OS.
# Gatekeeper assessment (spctl) has no Linux equivalent; Apple's notarization verdict and
# the stapled ticket stand in for it.
set -euo pipefail

if [[ $# -lt 1 || $# -gt 3 ]]; then
    echo "Usage: $0 <app-path> [dmg-path] [require-stapled]" >&2
    exit 2
fi
app_path="$1"
dmg_path="${2:-}"
require_stapled="${3:-false}"
repository_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
: "${MACOS_IDENTITY:?MACOS_IDENTITY is required}"
: "${MACOS_TEAM_ID:?MACOS_TEAM_ID is required}"
: "${MACOS_ARCHITECTURE:?MACOS_ARCHITECTURE is required}"

if [[ ! -d "$app_path" || -L "$app_path" ]]; then
    echo "A real application bundle is required: $app_path" >&2
    exit 1
fi
if [[ ! "$MACOS_IDENTITY" == "Developer ID Application:"* ]]; then
    echo "MACOS_IDENTITY must be a Developer ID Application identity." >&2
    exit 1
fi
if [[ ! "$MACOS_TEAM_ID" =~ ^[A-Z0-9]{10}$ ]]; then
    echo "MACOS_TEAM_ID must be a 10-character Apple Team ID." >&2
    exit 1
fi
case "$MACOS_ARCHITECTURE" in
    arm64) biometric_platform="macos-arm64" ;;
    x64) biometric_platform="macos-x64" ;;
    *)
        echo "Unsupported macOS release architecture: $MACOS_ARCHITECTURE" >&2
        exit 1
        ;;
esac
case "$require_stapled" in true|false) ;; *)
    echo "require-stapled must be true or false." >&2
    exit 2
    ;;
esac
for command_name in find python3 readlink rcodesign sha256sum; do
    command -v "$command_name" >/dev/null 2>&1 || {
        echo "$command_name is required for macOS release verification." >&2
        exit 1
    }
done

special_entry="$(find "$app_path" ! -type f ! -type d ! -type l -print -quit)"
if [[ -n "$special_entry" ]]; then
    echo "The application bundle contains an unsupported special filesystem entry: $special_entry" >&2
    exit 1
fi
app_root="$(realpath "$app_path")"
while IFS= read -r -d '' symlink_path; do
    symlink_target="$(readlink "$symlink_path")"
    if [[ -z "$symlink_target" || "$symlink_target" == /* ]]; then
        echo "The application bundle contains an unsafe symlink: $symlink_path" >&2
        exit 1
    fi
    resolved="$(realpath -e "$symlink_path" 2>/dev/null || true)"
    if [[ -z "$resolved" || "$resolved" != "$app_root"/* ]]; then
        echo "The application bundle contains a broken or escaping symlink: $symlink_path" >&2
        exit 1
    fi
done < <(find "$app_path" -type l -print0)

signature_policy=(
    python3 -I "$repository_root/scripts/apple-linux/verify-macos-signature.py"
    --identity "$MACOS_IDENTITY" --team "$MACOS_TEAM_ID"
    --require-runtime --require-timestamp
)
# Every nested Mach-O: Developer ID signer, team, timestamp, Hardened Runtime, and no
# "Forbidden macOS hardened-runtime exception on:" entitlement.
signature_report="$(mktemp "${TMPDIR:-/tmp}/passvault-signature-report.XXXXXX")"
trap 'rm -f -- "$signature_report"' EXIT
"${signature_policy[@]}" --tree "$app_path" --report "$signature_report"
while IFS= read -r macho_path; do
    rcodesign verify "$macho_path" >/dev/null
done < <(python3 -I -c 'import json,sys; [print(e["path"]) for e in json.load(open(sys.argv[1]))["macho"]]' "$signature_report" | sort -u)
python3 -I "$repository_root/scripts/apple-linux/verify-macho.py" \
    --arch "$MACOS_ARCHITECTURE" --platform macos --max-minos 11.0 \
    --require-signature --tree "$app_path"

bridge_count="$(find "$app_path" -type f -name 'libpassvault_biometric.dylib' | wc -l | tr -d ' ')"
manifest_count="$(find "$app_path" -type f -name 'bridge.properties' | wc -l | tr -d ' ')"
if [[ "$bridge_count" != 1 || "$manifest_count" != 1 ]]; then
    echo "Expected exactly one macOS biometric bridge and manifest; found $bridge_count bridge(s) and $manifest_count manifest(s)." >&2
    exit 1
fi
bridge_path="$(find "$app_path" -type f -name 'libpassvault_biometric.dylib' -print)"
bridge_manifest="$(find "$app_path" -type f -name 'bridge.properties' -print)"
if [[ "$(dirname "$bridge_path")" != "$(dirname "$bridge_manifest")" ]]; then
    echo "The macOS biometric bridge and manifest are not co-located." >&2
    exit 1
fi
expected_bridge_directory="$app_path/Contents/app/resources/native/$biometric_platform"
if [[ "$(dirname "$bridge_path")" != "$expected_bridge_directory" ]]; then
    echo "The macOS biometric bridge is outside its reviewed platform resource directory." >&2
    exit 1
fi
if [[ "$(find "$expected_bridge_directory" -mindepth 1 -maxdepth 1 -print | wc -l | tr -d ' ')" != 2 ]]; then
    echo "The macOS biometric bridge resource directory contains unexpected entries." >&2
    exit 1
fi
if [[ "$(wc -l < "$bridge_manifest" | tr -d ' ')" != 5 ]] ||
    ! grep -Fqx 'abi=1' "$bridge_manifest" ||
    ! grep -Fqx "platform=$biometric_platform" "$bridge_manifest" ||
    ! grep -Fqx 'library=libpassvault_biometric.dylib' "$bridge_manifest" ||
    ! grep -Fqx 'integrity=sha256-or-developer-id' "$bridge_manifest" ||
    ! grep -Eq '^sha256=[0-9a-f]{64}$' "$bridge_manifest"; then
    echo "The macOS biometric bridge manifest violates release policy." >&2
    exit 1
fi
if ! python3 -I "$repository_root/scripts/apple-linux/verify-macho.py" \
    --arch "$MACOS_ARCHITECTURE" --platform macos --max-minos 11.0 \
    --dylib "$bridge_path" --install-name '@loader_path/libpassvault_biometric.dylib' >/dev/null; then
    echo "The macOS biometric bridge has an unsafe install name." >&2
    exit 1
fi
manifest_checksum="$(sed -n 's/^sha256=//p' "$bridge_manifest")"
actual_checksum="$(sha256sum "$bridge_path" | awk '{print $1}')"
if [[ "$actual_checksum" != "$manifest_checksum" ]]; then
    # Signing changes Mach-O bytes after the unsigned staging checksum is
    # emitted. The mandatory nested Developer ID verification is the
    # authenticated release binding in this case.
    "${signature_policy[@]}" --file "$bridge_path" >/dev/null
fi

if [[ -n "$dmg_path" ]]; then
    if [[ ! -f "$dmg_path" || -L "$dmg_path" ]]; then
        echo "A real DMG is required: $dmg_path" >&2
        exit 1
    fi
    stapled_args=()
    if [[ "$require_stapled" == true ]]; then
        stapled_args=(--require-ticket)
    fi
    python3 -I "$repository_root/scripts/apple-linux/verify-macos-signature.py" \
        --identity "$MACOS_IDENTITY" --team "$MACOS_TEAM_ID" --require-timestamp \
        --dmg "$dmg_path" "${stapled_args[@]}"
elif [[ "$require_stapled" == true ]]; then
    echo "Stapled verification requires a DMG path." >&2
    exit 1
fi
echo "Verified the nested Mach-O objects, the app signature, and requested DMG gates."
