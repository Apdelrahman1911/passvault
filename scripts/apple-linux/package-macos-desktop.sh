#!/usr/bin/env bash
# Build, sign and verify the PassVault macOS Desktop app image on a Linux runner.
#
#   scripts/apple-linux/package-macos-desktop.sh macos-arm64|macos-x64 OUT_DIR
#
# Requires APPLE_XCODE_APP and LLVM_HOME (.github/actions/apple-linux-setup), rcodesign on
# PATH and the pinned Temurin JDKs in APPLE_TOOLS (scripts/apple-linux/install-tools.sh).
# Without MACOS_SIGN_P12_FILE the image is ad-hoc signed with the hardened-runtime flag, like
# the unsigned macOS candidate. With MACOS_SIGN_P12_FILE and MACOS_SIGN_P12_PASSWORD_FILE it
# is signed with that Developer ID Application identity and a secure timestamp.
#
# The biometric bridge is signed before Gradle stages it: the runtime loader accepts an
# ad-hoc bridge only when its bytes match the staged SHA-256 manifest, so the bundle signing
# pass excludes it. Output: OUT_DIR/image/PassVault.app, OUT_DIR/PassVault-<target>.zip and
# OUT_DIR/macho-report.json.
set -euo pipefail

target=${1:?usage: package-macos-desktop.sh macos-arm64|macos-x64 OUT_DIR}
out=${2:?usage: package-macos-desktop.sh macos-arm64|macos-x64 OUT_DIR}
case $target in
  macos-arm64) arch=arm64 jdk=temurin-mac-aarch64 ;;
  macos-x64) arch=x64 jdk=temurin-mac-x64 ;;
  *) echo "Unsupported macOS Desktop target: $target" >&2; exit 2 ;;
esac
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
tools=${APPLE_TOOLS:?APPLE_TOOLS must name the install-tools.sh destination}
command -v rcodesign >/dev/null || { echo "rcodesign is not on PATH" >&2; exit 1; }
mkdir -p "$out"
out=$(cd "$out" && pwd)
rm -rf "$out/bridge" "$out/image"
mkdir -p "$out/bridge"

sign_args=()
if [[ -n ${MACOS_SIGN_P12_FILE:-} ]]; then
  [[ -n ${MACOS_SIGN_P12_PASSWORD_FILE:-} ]] || {
    echo "MACOS_SIGN_P12_FILE requires MACOS_SIGN_P12_PASSWORD_FILE" >&2; exit 1; }
  sign_args=(--p12-file "$MACOS_SIGN_P12_FILE" --p12-password-file "$MACOS_SIGN_P12_PASSWORD_FILE")
  echo "Signing with the Developer ID Application identity."
else
  echo "Ad-hoc signing (unsigned candidate)."
fi

bridge="$out/bridge/libpassvault_biometric.dylib"
bash "$root/scripts/apple-linux/build-macos-biometric-bridge.sh" "$target" "$bridge"
rcodesign sign "${sign_args[@]}" --code-signature-flags runtime "$bridge" >/dev/null

gradle_properties=(
  "-Ppassvault.desktop.crossTarget=$target"
  "-Ppassvault.desktop.biometricBridge=$bridge"
  "-Ppassvault.desktop.crossImage=$out/image"
)
(cd "$root" && ./gradlew :app-desktop:stageMacOsCrossAppContent "${gradle_properties[@]}" --stacktrace)

cross="$root/app-desktop/build/macos-cross/$target"
python3 -I "$root/scripts/apple-linux/assemble-macos-desktop-app.py" \
  --content "$cross/content" --launch "$cross/launch.json" \
  --linux-jdk "$tools/temurin-linux" --mac-jdk "$tools/$jdk" \
  --icon "$root/app-desktop/resources/macos/icon.icns" --out "$out/image"
app="$out/image/PassVault.app"

bridge_sha=$(sha256sum "$bridge" | cut -d' ' -f1)
macos_resources="$root/app-desktop/resources/macos"
# Unscoped flags reach every nested Mach-O. The JIT-only runtime entitlements cover the
# launcher and the Java runtime; Developer ID builds give the launcher the production set.
app_entitlements="$macos_resources/PassVault.runtime.entitlements"
if [[ ${#sign_args[@]} -gt 0 ]]; then
  app_entitlements="$macos_resources/PassVault.entitlements"
fi
rcodesign sign "${sign_args[@]}" \
  --code-signature-flags runtime \
  --entitlements-xml-file "Contents/MacOS/PassVault:$app_entitlements" \
  --entitlements-xml-file "Contents/runtime:$macos_resources/PassVault.runtime.entitlements" \
  --exclude '**/libpassvault_biometric.dylib' \
  "$app" >/dev/null

staged=$(find "$app/Contents/app/resources" -name libpassvault_biometric.dylib -type f)
[[ $(printf '%s\n' "$staged" | grep -c .) -eq 1 ]] || {
  echo "Expected exactly one staged biometric bridge in the app image." >&2; exit 1; }
[[ $(sha256sum "$staged" | cut -d' ' -f1) == "$bridge_sha" ]] || {
  echo "Bundle signing changed the checksum-bound biometric bridge." >&2; exit 1; }

python3 -I "$root/scripts/apple-linux/verify-macho.py" --arch "$arch" --platform macos \
  --max-minos 11.0 --require-signature --tree "$app" --report "$out/macho-report.json"
(cd "$root" && ./gradlew :app-desktop:verifyMacOsCrossImage "${gradle_properties[@]}" --stacktrace)

rm -f "$out/PassVault-$target.zip"
(cd "$out/image" && zip -qry "$out/PassVault-$target.zip" PassVault.app)
echo "macOS Desktop $target image: $app"
