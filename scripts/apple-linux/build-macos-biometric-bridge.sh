#!/usr/bin/env bash
# Cross-compile the reviewed Desktop biometric bridge for macOS on Linux.
#
#   build-macos-biometric-bridge.sh macos-arm64|macos-x64 OUT_DYLIB
#
# Mirrors app-desktop/native/biometric-bridge/CMakeLists.txt (APPLE branch): ObjC++ with ARC,
# hidden visibility, stack protector, -Wall -Wextra -Werror, dead_strip, @loader_path install
# name and the Foundation, LocalAuthentication and Security frameworks. It compiles with
# clang-20 against the harvested MacOSX SDK ($APPLE_XCODE_APP) and links with ld64.lld.
set -euo pipefail

target=${1:?target}
out=${2:?output dylib}
case "$target" in
  macos-arm64) triple=arm64-apple-macos11.0 ;;
  macos-x64) triple=x86_64-apple-macos11.0 ;;
  *) echo "unsupported target: $target" >&2; exit 2 ;;
esac
: "${APPLE_XCODE_APP:?run fetch-apple-inputs.sh first}"
llvm=${LLVM_HOME:-/usr/lib/llvm-20}
sdk=$(find "$APPLE_XCODE_APP/Contents/Developer/Platforms/MacOSX.platform/Developer/SDKs" \
  -mindepth 1 -maxdepth 1 -name 'MacOSX*.sdk' ! -type l -print -quit)
test -d "$sdk/System/Library/Frameworks/LocalAuthentication.framework"
source_dir=$(cd "$(dirname "$0")/../../app-desktop/native/biometric-bridge" && pwd)
mkdir -p "$(dirname "$out")"

"$llvm/bin/clang++" \
  -target "$triple" -isysroot "$sdk" -stdlib=libc++ -std=c++20 \
  -x objective-c++ -fobjc-arc -fvisibility=hidden -fstack-protector-strong -fPIC \
  -O2 -DNDEBUG -DPASSVAULT_BIOMETRIC_BUILD=1 -Wall -Wextra -Werror \
  -I "$source_dir/include" \
  -dynamiclib -fuse-ld=lld --ld-path="$llvm/bin/ld64.lld" \
  -Wl,-dead_strip -Wl,-install_name,@loader_path/libpassvault_biometric.dylib \
  -framework Foundation -framework LocalAuthentication -framework Security \
  -o "$out" "$source_dir/src/macos/passvault_biometric_macos.mm"

python3 -I "$(dirname "$0")/verify-macho.py" --arch "${target#macos-}" --platform macos --max-minos 11.0 \
  --dylib "$out" --install-name @loader_path/libpassvault_biometric.dylib
echo "built $out ($triple, SDK $(basename "$sdk"))"
