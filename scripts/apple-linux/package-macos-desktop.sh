#!/usr/bin/env bash
# Build, sign and verify the PassVault macOS Desktop app image on a Linux runner.
#
#   scripts/apple-linux/package-macos-desktop.sh macos-arm64|macos-x64 OUT_DIR [GRADLE_ARG...]
#
# Requires MACOSX_SDKROOT and LLVM_HOME (.github/actions/apple-linux-setup), rcodesign on
# PATH and the pinned Temurin JDKs in APPLE_TOOLS (scripts/apple-linux/install-tools.sh).
# The image is the unsigned candidate: plain ad-hoc signed without Hardened Runtime so
# real macOS hosts can launch it directly (Hardened Runtime without a Developer ID Team ID
# triggers AMFI Library Validation failures on bundled dylibs like libjli.dylib). Release
# signing re-signs the promoted image with Developer ID + Hardened Runtime
# (scripts/package-promoted-macos-app.sh).
#
# The biometric bridge is signed before Gradle stages it: the runtime loader accepts an
# ad-hoc bridge only when its bytes match the staged SHA-256 manifest, so the bundle signing
# pass excludes it. Output: OUT_DIR/image/PassVault.app, OUT_DIR/PassVault-<target>.zip and
# OUT_DIR/macho-report.json.
set -euo pipefail

target=${1:?usage: package-macos-desktop.sh macos-arm64|macos-x64 OUT_DIR}
out=${2:?usage: package-macos-desktop.sh macos-arm64|macos-x64 OUT_DIR}
shift 2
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
rm -rf "$out/bridge" "$out/safari" "$out/image"
mkdir -p "$out/bridge" "$out/safari"

bridge="$out/bridge/libpassvault_biometric.dylib"
bash "$root/scripts/apple-linux/build-macos-biometric-bridge.sh" "$target" "$bridge"
rcodesign sign "$bridge" >/dev/null

safari_version=""
for arg in "$@"; do
  case "$arg" in
    -Ppassvault.versionName=*) safari_version=${arg#-Ppassvault.versionName=} ;;
  esac
done
if [[ -z "$safari_version" && -f "$root/version.properties" ]]; then
  safari_version=$(sed -nE 's/^VERSION_NAME=([^[:space:]]+)$/\1/p' "$root/version.properties" | head -n 1)
fi
safari_appex="$out/safari/PassVaultSafariExtension.appex"
if [[ -n "$safari_version" ]]; then
  bash "$root/scripts/apple-linux/build-macos-safari-extension.sh" "$target" "$safari_appex" "$safari_version"
else
  bash "$root/scripts/apple-linux/build-macos-safari-extension.sh" "$target" "$safari_appex"
fi

gradle_properties=(
  "-Ppassvault.desktop.crossTarget=$target"
  "-Ppassvault.desktop.biometricBridge=$bridge"
  "-Ppassvault.desktop.crossImage=$out/image"
  "$@"
)
(cd "$root" && scripts/gradle-resolution-retry.sh ./gradlew :app-desktop:stageMacOsCrossAppContent "${gradle_properties[@]}" --stacktrace)

cross="$root/app-desktop/build/macos-cross/$target"
python3 -I "$root/scripts/apple-linux/assemble-macos-desktop-app.py" \
  --content "$cross/content" --launch "$cross/launch.json" \
  --linux-jdk "$tools/temurin-linux" --mac-jdk "$tools/$jdk" \
  --icon "$root/app-desktop/resources/macos/icon.icns" \
  --safari-extension "$safari_appex" \
  --out "$out/image"
app="$out/image/PassVault.app"

bridge_sha=$(sha256sum "$bridge" | cut -d' ' -f1)
macos_resources="$root/app-desktop/resources/macos"
# rcodesign preserves existing CodeDirectory flags (such as Temurin's CS_RUNTIME) unless
# --code-signature-flags is explicitly set; passing linker-signed overrides preserved flags
# and rcodesign strips linker-signed during CodeDirectory emission, leaving pure CS_ADHOC.
# Plain ad-hoc signing omits Hardened Runtime because macOS AMFI Library Validation rejects
# ad-hoc dylib loading when TeamIdentifier is unset; Developer ID promotion re-signs with
# Hardened Runtime and a real Team ID. Every nested Mach-O still receives the JIT-only
# runtime entitlements by path (replacing Temurin's forbidden allow-unsigned-executable-memory
# on jspawnhelper, while excluding the checksum-bound bridge).
runtime_entitlements="$macos_resources/PassVault.runtime.entitlements"
adhoc_flags=(--code-signature-flags linker-signed --code-signature-flags "Contents/runtime:linker-signed")
nested_output=$(python3 -I "$root/scripts/apple-linux/macos-nested-signing-flags.py" \
  "$app" "$runtime_entitlements" --no-runtime --skip libpassvault_biometric.dylib)
mapfile -t nested_flags <<<"$nested_output"
[[ -n "$nested_output" ]] || { echo "No nested Mach-O files found in $app" >&2; exit 1; }
rcodesign sign \
  "${adhoc_flags[@]}" "${nested_flags[@]}" \
  --entitlements-xml-file "Contents/MacOS/PassVault:$runtime_entitlements" \
  --entitlements-xml-file "Contents/runtime:$runtime_entitlements" \
  --exclude '**/libpassvault_biometric.dylib' \
  "$app" >/dev/null

staged=$(find "$app/Contents/app/resources" -name libpassvault_biometric.dylib -type f)
[[ $(printf '%s\n' "$staged" | grep -c .) -eq 1 ]] || {
  echo "Expected exactly one staged biometric bridge in the app image." >&2; exit 1; }
[[ $(sha256sum "$staged" | cut -d' ' -f1) == "$bridge_sha" ]] || {
  echo "Bundle signing changed the checksum-bound biometric bridge." >&2; exit 1; }
test -x "$app/Contents/MacOS/passvault-mcp"
test -f "$app/Contents/app/passvault-mcp.cfg"
test -x "$app/Contents/PlugIns/PassVaultSafariExtension.appex/Contents/MacOS/PassVaultSafariExtension"
test -f "$app/Contents/PlugIns/PassVaultSafariExtension.appex/Contents/Resources/manifest.json"

python3 -I "$root/scripts/apple-linux/verify-macho.py" --arch "$arch" --platform macos \
  --max-minos 11.0 --require-signature --tree "$app" --report "$out/macho-report.json"
# The verifier checks every CodeDirectory's page and entitlement hashes and ensures Hardened
# Runtime is not combined with an ad-hoc signature; rcodesign 0.29 verify rejects every
# ad-hoc signature (it parses the empty CMS blob as a certificate signature).
python3 -I "$root/scripts/apple-linux/verify-macos-signature.py" --adhoc --forbid-runtime \
  --tree "$app" --report "$out/signature-report.json"
(cd "$root" && ./gradlew :app-desktop:verifyMacOsCrossImage "${gradle_properties[@]}" --stacktrace)

rm -f "$out/PassVault-$target.zip"
(cd "$out/image" && zip -qry "$out/PassVault-$target.zip" PassVault.app)
echo "macOS Desktop $target image: $app"
