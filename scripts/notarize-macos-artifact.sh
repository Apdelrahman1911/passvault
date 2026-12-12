#!/usr/bin/env bash
# Sign, notarize and staple the PassVault DMG on a Linux runner with rcodesign.
#
#   MACOS_IDENTITY=... MACOS_TEAM_ID=... MACOS_ARCHITECTURE=arm64|x64 \
#   MACOS_SIGNING_DIR=<stage-apple-signing-identity.sh output> \
#   MACOS_NOTARY_KEY_JSON=<rcodesign encode-app-store-connect-api-key output> \
#     scripts/notarize-macos-artifact.sh <dmg-path> <app-path> [notarization-log-path]
#
# <app-path> is the signed PassVault.app that the DMG was built from. The DMG gets a
# timestamped Developer ID signature, goes to Apple's notary service through the App Store
# Connect API key, and receives the stapled ticket. The app and DMG are verified before
# submission and again after stapling (docs/APPLE_ON_LINUX_CI.md).
set -euo pipefail

if [[ $# -lt 2 || $# -gt 3 ]]; then
    echo "Usage: $0 <dmg-path> <app-path> [notarization-log-path]" >&2
    exit 1
fi
dmg_path="$1"
app_path="$2"
report_path="${3:-app-desktop/build/reports/macos-notarization.json}"
repository_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
: "${MACOS_IDENTITY:?MACOS_IDENTITY is required}"
: "${MACOS_TEAM_ID:?MACOS_TEAM_ID is required}"
: "${MACOS_ARCHITECTURE:?MACOS_ARCHITECTURE is required}"
: "${MACOS_SIGNING_DIR:?MACOS_SIGNING_DIR is required}"
: "${MACOS_NOTARY_KEY_JSON:?MACOS_NOTARY_KEY_JSON is required}"
for command_name in python3 rcodesign timeout; do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "$command_name is required for macOS release verification." >&2
        exit 1
    fi
done
if [[ ! -f "$dmg_path" || -L "$dmg_path" ]]; then
    echo "DMG not found: $dmg_path" >&2
    exit 1
fi
if [[ ! -d "$app_path" || -L "$app_path" ]]; then
    echo "PassVault.app was not found for signature verification." >&2
    exit 1
fi
if [[ ! -f "$MACOS_NOTARY_KEY_JSON" || -L "$MACOS_NOTARY_KEY_JSON" ]]; then
    echo "The App Store Connect notary key is missing or unsafe." >&2
    exit 1
fi
submit_log="$(mktemp "${TMPDIR:-/tmp}/passvault-notary-submit.XXXXXX")"
trap 'rm -f -- "$submit_log"' EXIT

"$repository_root/scripts/verify-macos-release-artifact.sh" "$app_path"
rcodesign sign \
    --p12-file "$MACOS_SIGNING_DIR/identity.p12" \
    --p12-password-file "$MACOS_SIGNING_DIR/p12-password" \
    --team-name "$MACOS_TEAM_ID" \
    "$dmg_path"
"$repository_root/scripts/verify-macos-release-artifact.sh" "$app_path" "$dmg_path" false

mkdir -p "$(dirname "$report_path")"
set +e
timeout 45m rcodesign notary-submit \
    --api-key-file "$MACOS_NOTARY_KEY_JSON" \
    --wait --max-wait-seconds 2400 \
    --staple \
    "$dmg_path" 2>&1 | tee "$submit_log"
submit_status=${PIPESTATUS[0]}
set -e
submission_id="$(grep -Eo '[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}' \
    "$submit_log" | head -n 1 || true)"
if [[ -z "$submission_id" ]]; then
    echo "Apple notarization did not return a submission ID." >&2
    exit 1
fi
rcodesign notary-log --api-key-file "$MACOS_NOTARY_KEY_JSON" "$submission_id" > "$report_path"
status="$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1])).get("status", ""))' \
    "$report_path" 2>/dev/null || true)"
if [[ "$submit_status" -ne 0 || "$status" != "Accepted" ]]; then
    cat "$report_path" >&2
    echo "Apple notarization was not accepted: ${status:-unknown}" >&2
    exit 1
fi
"$repository_root/scripts/verify-macos-release-artifact.sh" "$app_path" "$dmg_path" true
echo "macOS Developer ID signature, notarization and stapling checks passed."
