#!/usr/bin/env bash
# Prepare the Linux-hosted Kotlin/Native Apple toolchain for ONE Konan target.
#
#   scripts/apple-linux/prepare-kotlin-target.sh ios_simulator_arm64|ios_arm64
#
# Requires: the darwin Swift SDK that ios-linux/darwinkit's actions/setup-apple-sdk installed
# with xtool under XDG_CONFIG_HOME, APPLE_XCODE_TOOLCHAIN_USR (fetch-apple-inputs.sh
# toolchain), KOTLIN_LINUX_APPLE (fetch-kotlin-linux-apple.sh), LLVM 20 at LLVM_HOME and
# APPLE_LINUX_ROOT (job-private work root). Writes "$APPLE_LINUX_ROOT/env-<target>.sh".
# The kotlin-linux-apple overlay enables exactly one Apple target per Gradle invocation;
# each target gets its own XTOOL_WORK and SDKROOT.
set -euo pipefail
umask 077

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
target=${1:?ios_simulator_arm64|ios_arm64}
case "$target" in
  ios_simulator_arm64) triple=arm64-apple-ios-simulator ;;
  ios_arm64) triple=arm64-apple-ios ;;
  *) echo "Unsupported target $target (iosX64 is not declared by PassVault)" >&2; exit 2 ;;
esac
: "${APPLE_XCODE_TOOLCHAIN_USR:?}" "${KOTLIN_LINUX_APPLE:?}" "${APPLE_LINUX_ROOT:?}" "${XDG_CONFIG_HOME:?}"
export LLVM_HOME=${LLVM_HOME:-/usr/lib/llvm-20}
mkdir -p "$APPLE_LINUX_ROOT"
# xtool's darwin Swift SDK, installed by darwinkit's setup-apple-sdk (xtool sdk install --slim).
bundle=""
for candidate in "$XDG_CONFIG_HOME/xtool/swift-sdks/darwin.xtoolsdk" \
    "$XDG_CONFIG_HOME/swiftpm/swift-sdks/darwin.artifactbundle"; do
  if [[ -f "$candidate/swift-sdk.json" ]]; then bundle=$(realpath -e "$candidate"); break; fi
done
[[ -n $bundle ]] || { echo "No xtool darwin Swift SDK under $XDG_CONFIG_HOME (run darwinkit setup-apple-sdk first)" >&2; exit 1; }
export LD64_LLD
LD64_LLD=$(find "$bundle" -path '*/bin/orig/ld64.lld' -type f -perm -u+x -print -quit)
[[ -n $LD64_LLD ]] || { echo "xtool's ld64.lld is missing from $bundle" >&2; exit 1; }
export APPLE_TOOLCHAIN="$APPLE_LINUX_ROOT/toolchain"
if [[ ! -d "$APPLE_TOOLCHAIN" ]]; then
  bash "$KOTLIN_LINUX_APPLE/scripts/toolchain.sh" "$APPLE_TOOLCHAIN" "$LLVM_HOME" "$APPLE_XCODE_TOOLCHAIN_USR"
fi
sdk=$(jq -er --arg triple "$triple" '.targetTriples[$triple].sdkRootPath' "$bundle/swift-sdk.json")
export SDKROOT
SDKROOT=$(realpath -e "$bundle/$sdk")
export KOTLIN_VERSION
KOTLIN_VERSION=$(sed -nE 's/^kotlin = "([^"]+)"$/\1/p' "$repo/gradle/libs.versions.toml")
[[ -n $KOTLIN_VERSION ]]
export IOS_MIN
IOS_MIN=$(python3 -I - "$repo/iosApp/iosApp.xcodeproj/project.pbxproj" <<'PY'
import re, sys
floors = set(re.findall(r"IPHONEOS_DEPLOYMENT_TARGET = ([0-9.]+);", open(sys.argv[1]).read()))
assert len(floors) == 1, floors
print(floors.pop())
PY
)
# repos.init.gradle keeps PassVault's own plugin repository order for APP=passvault.
export APP=passvault XTOOL_KONAN_TARGET=$target XTOOL_WORK="$APPLE_LINUX_ROOT/work-$target"
export XTOOL_NATIVE_TOOL="$KOTLIN_LINUX_APPLE/scripts/native-tool"
# Download the pinned Kotlin/Native release archives once per job for every target
# (prepare.sh verifies them again against the overlay's SHA-256 manifest).
export KOTLIN_RELEASE_ARCHIVES="$APPLE_LINUX_ROOT/kotlin-release-$KOTLIN_VERSION"
if [[ ! -f "$KOTLIN_RELEASE_ARCHIVES/.verified" ]]; then
  mkdir -p "$KOTLIN_RELEASE_ARCHIVES"
  while read -r digest url; do
    archive="$KOTLIN_RELEASE_ARCHIVES/${url##*/}"
    curl -fsSL --proto '=https' --retry 5 --retry-all-errors --retry-delay 5 "$url" -o "$archive"
    printf '%s  %s\n' "$digest" "$archive" | sha256sum -c - >/dev/null
  done < "$KOTLIN_LINUX_APPLE/public-tool-inputs/kotlin-$KOTLIN_VERSION.sha256"
  touch "$KOTLIN_RELEASE_ARCHIVES/.verified"
fi
# Kotlin/Native's own Linux host dependencies (LLVM essentials, libffi), verified here and
# seeded into each step's private KONAN_DATA_DIR by run-ios-gradle.sh / build-ios-app.sh.
export KONAN_HOST_INPUTS="$APPLE_LINUX_ROOT/konan-host-inputs"
if [[ ! -f "$KONAN_HOST_INPUTS/.verified" ]]; then
  mkdir -p "$KONAN_HOST_INPUTS"
  while read -r digest url; do
    archive="$KONAN_HOST_INPUTS/${url##*/}"
    curl -fsSL --proto '=https' --retry 5 --retry-all-errors --retry-delay 5 "$url" -o "$archive"
    printf '%s  %s\n' "$digest" "$archive" | sha256sum -c - >/dev/null
  done < "$KOTLIN_LINUX_APPLE/public-tool-inputs/konan-linux-x64.sha256"
  touch "$KONAN_HOST_INPUTS/.verified"
fi
rm -rf "$XTOOL_WORK"
mkdir -p "$XTOOL_WORK"
started=$(date +%s)
"$KOTLIN_LINUX_APPLE/scripts/build-fast.sh"
"$KOTLIN_LINUX_APPLE/scripts/prepare.sh"
echo "prepared target=$target kotlin=$KOTLIN_VERSION ios_min=$IOS_MIN sdk=$(basename "$SDKROOT") seconds=$(( $(date +%s) - started ))"
env_file="$APPLE_LINUX_ROOT/env-$target.sh"
{
  for name in LLVM_HOME XDG_CONFIG_HOME LD64_LLD APPLE_TOOLCHAIN SDKROOT KOTLIN_VERSION IOS_MIN \
    APP XTOOL_KONAN_TARGET XTOOL_WORK XTOOL_NATIVE_TOOL KOTLIN_LINUX_APPLE KONAN_HOST_INPUTS; do
    printf 'export %s=%q\n' "$name" "${!name}"
  done
} > "$env_file"
