#!/usr/bin/env bash
# Cross-compile and assemble the unsigned PassVault Safari Web Extension (.appex) on Linux.
#
#   build-macos-safari-extension.sh macos-arm64|macos-x64 OUT_APPEX [VERSION]
#
# Compiles browser-extension/safari/SafariWebExtensionHandler.m with clang-20 against
# MACOSX_SDKROOT (Foundation + SafariServices) and links with ld64.lld, then stages
# Contents/Info.plist and the built browser-extension/dist/safari web resources.
set -euo pipefail

target=${1:?target}
out=${2:?output .appex path}
version=${3:-1.0.0}
case "$target" in
  macos-arm64) triple=arm64-apple-macos11.0; arch=arm64 ;;
  macos-x64) triple=x86_64-apple-macos11.0; arch=x64 ;;
  *) echo "unsupported target: $target" >&2; exit 2 ;;
esac
: "${MACOSX_SDKROOT:?run .github/actions/apple-linux-setup (darwinkit setup-apple-sdk) first}"
llvm=${LLVM_HOME:-/usr/lib/llvm-20}
sdk=$(realpath -e "$MACOSX_SDKROOT")
test -d "$sdk/System/Library/Frameworks/SafariServices.framework"

root=$(cd "$(dirname "$0")/../.." && pwd)
ext_root="$root/browser-extension"
safari_dist="$ext_root/dist/safari"
if [[ ! -f "$safari_dist/manifest.json" ]]; then
  npm --prefix "$ext_root" ci --no-audit --no-fund
  npm --prefix "$ext_root" run build
fi
test -f "$safari_dist/manifest.json"

rm -rf "$out"
mkdir -p "$out/Contents/MacOS" "$out/Contents/Resources"

bin="$out/Contents/MacOS/PassVaultSafariExtension"
"$llvm/bin/clang" \
  -target "$triple" -isysroot "$sdk" \
  -x objective-c -fobjc-arc -fapplication-extension -fvisibility=hidden -fstack-protector-strong \
  -O2 -DNDEBUG -Wall -Wextra -Werror \
  -fuse-ld=lld --ld-path="$llvm/bin/ld64.lld" \
  -Wl,-dead_strip \
  -framework Foundation -framework SafariServices \
  -o "$bin" "$ext_root/safari/SafariWebExtensionHandler.m"

chmod 755 "$bin"
python3 -I "$(dirname "$0")/verify-macho.py" --arch "$arch" --platform macos --max-minos 11.0 --tree "$out"

cp -R "$safari_dist/." "$out/Contents/Resources/"
python3 -I - "$out/Contents/Info.plist" "$version" <<'PY'
import plistlib, re, sys
from pathlib import Path

plist_path = Path(sys.argv[1])
raw_version = sys.argv[2]
match = re.match(r"^(\d+\.\d+\.\d+)", raw_version)
numeric = match.group(1) if match else "1.0.0"

info = {
    "CFBundleDevelopmentRegion": "en",
    "CFBundleDisplayName": "PassVault for Safari",
    "CFBundleExecutable": "PassVaultSafariExtension",
    "CFBundleIdentifier": "com.passvault.desktop.SafariExtension",
    "CFBundleInfoDictionaryVersion": "6.0",
    "CFBundleName": "PassVaultSafariExtension",
    "CFBundlePackageType": "XPC!",
    "CFBundleShortVersionString": numeric,
    "CFBundleVersion": numeric,
    "LSMinimumSystemVersion": "11.0",
    "NSHumanReadableCopyright": "Copyright © 2026 PassVault. All rights reserved.",
    "PassVaultAppGroup": "group.com.passvault.desktop",
    "NSExtension": {
        "NSExtensionPointIdentifier": "com.apple.Safari.web-extension",
        "NSExtensionPrincipalClass": "PassVaultSafariExtensionHandler",
    },
}
with plist_path.open("wb") as handle:
    plistlib.dump(info, handle)
PY

echo "built $out ($triple, SDK $(basename "$sdk"))"
