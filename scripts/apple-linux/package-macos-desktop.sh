#!/usr/bin/env bash
# Build, sign and verify the PassVault macOS Desktop app image on a Linux runner.
#
#   scripts/apple-linux/package-macos-desktop.sh macos-arm64|macos-x64 OUT_DIR [GRADLE_ARG...]
#
# Requires MACOSX_SDKROOT and LLVM_HOME (.github/actions/apple-linux-setup), rcodesign on
# PATH and the pinned Temurin JDKs in APPLE_TOOLS (scripts/apple-linux/install-tools.sh).
# The image is the unsigned candidate: ad-hoc signed with the hardened-runtime flag. Release
# signing re-signs the promoted image (scripts/package-promoted-macos-app.sh).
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
rm -rf "$out/bridge" "$out/image"
mkdir -p "$out/bridge"

bridge="$out/bridge/libpassvault_biometric.dylib"
bash "$root/scripts/apple-linux/build-macos-biometric-bridge.sh" "$target" "$bridge"
rcodesign sign --code-signature-flags runtime "$bridge" >/dev/null

gradle_properties=(
  "-Ppassvault.desktop.crossTarget=$target"
  "-Ppassvault.desktop.biometricBridge=$bridge"
  "-Ppassvault.desktop.crossImage=$out/image"
  "$@"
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
# rcodesign applies unscoped flags to the main executable only, so request the Hardened Runtime
# for every nested Mach-O by path (the checksum-bound bridge is excluded from signing). The
# JIT-only runtime entitlements cover the launcher and the Java runtime; the restricted
# production set needs a Developer ID profile.
runtime_flags=(--code-signature-flags runtime --code-signature-flags "Contents/runtime:runtime")
while IFS= read -r nested; do
  runtime_flags+=(--code-signature-flags "$nested:runtime")
done < <(python3 -I - "$app" <<'PY'
import os, sys
root = sys.argv[1]
magics = {b"\xcf\xfa\xed\xfe", b"\xce\xfa\xed\xfe", b"\xca\xfe\xba\xbe"}
for directory, _, files in os.walk(root):
    for name in sorted(files):
        path = os.path.join(directory, name)
        if os.path.islink(path) or name == "libpassvault_biometric.dylib":
            continue
        with open(path, "rb") as handle:
            if handle.read(4) in magics:
                print(os.path.relpath(path, root))
PY
)
rcodesign sign \
  "${runtime_flags[@]}" \
  --entitlements-xml-file "Contents/MacOS/PassVault:$macos_resources/PassVault.runtime.entitlements" \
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
python3 -I "$root/scripts/apple-linux/verify-macos-signature.py" --adhoc --require-runtime \
  --tree "$app" --report "$out/signature-report.json"
while IFS= read -r macho_path; do
  rcodesign verify "$macho_path" >/dev/null
done < <(python3 -I -c 'import json,sys; [print(e["path"]) for e in json.load(open(sys.argv[1]))["macho"]]' \
  "$out/signature-report.json" | sort -u)
(cd "$root" && ./gradlew :app-desktop:verifyMacOsCrossImage "${gradle_properties[@]}" --stacktrace)

rm -f "$out/PassVault-$target.zip"
(cd "$out/image" && zip -qry "$out/PassVault-$target.zip" PassVault.app)
echo "macOS Desktop $target image: $app"
