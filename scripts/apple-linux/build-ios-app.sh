#!/usr/bin/env bash
# Build PassVault's original SwiftUI host and Kotlin framework on Linux with xtool.
#
#   scripts/apple-linux/build-ios-app.sh simulator|store-simulator|device|device-debug OUT_DIR
#
# simulator:       Debug arm64 iOS Simulator .app (com.passvault.ios.debug) for x86sim.
# store-simulator: Release arm64 iOS Simulator .app (com.passvault.ios) for App Store
#                  screenshots in x86sim.
# device:          Release arm64 iPhoneOS .ipa (com.passvault.ios), unsigned; sign with
#                  scripts/apple-linux/sign-ios-ipa.sh (rcodesign).
# device-debug:    Debug arm64 iPhoneOS .ipa (com.passvault.ios.debug), unsigned; fast
#                  unoptimized Kotlin/Native link for direct physical iPhone testing.
# Requires the prepared Konan target (prepare-kotlin-target.sh ios_simulator_arm64 or
# ios_arm64), xtool and actool on PATH. Store builds take the PASSVAULT_IOS_* overrides
# documented in scripts/apple-linux/ios_settings.py.
set -euo pipefail
umask 022
repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
kind=${1:?simulator|store-simulator|device|device-debug}
out=${2:?OUT_DIR}
case "$kind" in
  simulator) target=ios_simulator_arm64 mode=debug triple=arm64-apple-ios-simulator configuration=debug is_ipa=false ;;
  store-simulator) target=ios_simulator_arm64 mode=store-simulator triple=arm64-apple-ios-simulator configuration=release is_ipa=false ;;
  device) target=ios_arm64 mode=release triple=arm64-apple-ios configuration=release is_ipa=true ;;
  device-debug) target=ios_arm64 mode=device-debug triple=arm64-apple-ios configuration=debug is_ipa=true ;;
  *) echo "simulator|store-simulator|device|device-debug" >&2; exit 2 ;;
esac
: "${APPLE_LINUX_ROOT:?}"
# shellcheck disable=SC1090
source "$APPLE_LINUX_ROOT/env-$target.sh"
export PATH="$PATH:$LLVM_HOME/bin"
export KONAN_DATA_DIR=${KONAN_DATA_DIR:-$APPLE_LINUX_ROOT/konan}
# Seed the verified Konan host archives into this step's (possibly private) KONAN_DATA_DIR.
if [[ -n ${KONAN_DATA_DIR:-} ]]; then
  mkdir -p "$KONAN_DATA_DIR/dependencies/cache"
  cp -n -- "$KONAN_HOST_INPUTS/"*.tar.gz "$KONAN_DATA_DIR/dependencies/cache/"
fi
cd "$repo"
"$repo/scripts/apple-linux/trust-overlay-jars.sh" "$target"
mkdir -p .apple-linux "$out"
out=$(cd "$out" && pwd)
python3 -I scripts/apple-linux/render-xtool-yml.py "$mode" xtool.yml
rm -rf xtool
unset XTOOL_ACTOOL XTOOL_IBTOOL
args=(dev build --configuration "$configuration" --triple "$triple" --receipt .apple-linux/receipt.json)
$is_ipa && args+=(--ipa)
started=$(date +%s)
xtool "${args[@]}"
echo "xtool_build_seconds=$(( $(date +%s) - started ))"
if ! $is_ipa; then
  test -d xtool/PassVault.app
  rm -rf "$out/PassVault.app"
  cp -a xtool/PassVault.app "$out/PassVault.app"
  bundle="$out/PassVault.app"
else
  test -f xtool/PassVault.ipa
  if [[ -d xtool/PassVault.app.dSYM ]]; then
    (cd xtool && zip -qry "$out/PassVault.app.dSYM.zip" PassVault.app.dSYM)
  fi
  # The host link map (-map in render-xtool-yml.py) carries the live libsodium evidence.
  test -s .apple-linux/host-link.map
  cp .apple-linux/host-link.map "$out/PassVault-LinkMap.txt"
  bundle=$(mktemp -d "$APPLE_LINUX_ROOT/ipa.XXXXXX")
  (cd "$bundle" && unzip -q "$repo/xtool/PassVault.ipa")
  python3 -I - "$bundle/Payload/PassVault.app/Info.plist" <<'PY'
import plistlib, sys
from pathlib import Path
sys.path.insert(0, str(Path("scripts/apple-linux").resolve()))
from ios_settings import iphoneos_toolchain_metadata
plist_path = Path(sys.argv[1])
info = plistlib.loads(plist_path.read_bytes())
meta = iphoneos_toolchain_metadata()
changed = False
for k, v in meta.items():
    if info.get(k) != v:
        info[k] = v
        changed = True
if changed:
    plist_path.write_bytes(plistlib.dumps(info, fmt=plistlib.FMT_BINARY))
print("Injected/verified iPhoneOS DT* Info.plist keys:", sorted(meta.items()))
PY
  (cd "$bundle" && zip -qr -X "$out/PassVault-unsigned.ipa" Payload)
  bundle="$bundle/Payload/PassVault.app"
fi
cp .apple-linux/receipt.json "$out/xtool-receipt.json"
python3 -I scripts/apple-linux/verify-ios-bundle.py "$kind" "$bundle" | tee "$out/bundle-verification.json"
