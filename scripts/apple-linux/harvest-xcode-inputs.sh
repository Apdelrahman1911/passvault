#!/usr/bin/env bash
# Harvest the Apple build/simulator inputs that PassVault's ubuntu-24.04 Apple CI needs.
#
# Runs ONLY on an authorized macOS host with the qualified Xcode installed. It is not
# wired into any workflow: refresh the encrypted GHCR store manually, then update
# ci/apple-linux/inputs.lock (see docs/APPLE_ON_LINUX_CI.md, "Refreshing Apple inputs").
#
#   scripts/apple-linux/harvest-xcode-inputs.sh OUT_DIR [XCODE_APP]
#
# Produces in OUT_DIR (mode 0700):
#   xcode-sdk-input.tar.zst  Slim Xcode.app tree: iPhoneOS/iPhoneSimulator/MacOSX SDKs,
#                            platform frameworks (XCTest), XCTRunner.app, Swift/Clang
#                            toolchain resources. Unpacks into an empty "Xcode.app".
#   XcodeSystemResources.pkg Apple-signed simulator support package used by x86sim.
#   sdk.sha256, package.sha256, manifest.json
#
# Nothing produced here may be committed, attached to a release, or uploaded unencrypted.
set -euo pipefail
umask 077

out=${1:?usage: harvest-xcode-inputs.sh OUT_DIR [XCODE_APP]}
expected_version=27.2
expected_build=27B52
app=${2:-/Applications/Xcode_${expected_version}.app}

[[ "$(uname -s)" == Darwin ]] || { echo 'Run this on macOS.' >&2; exit 2; }
export DEVELOPER_DIR="$app/Contents/Developer"
version=$(xcodebuild -version)
grep -Fx "Xcode $expected_version" <<< "$version"
grep -Fx "Build version $expected_build" <<< "$version"
mkdir -m 700 "$out"
out=$(cd "$out" && pwd)

pkg="$app/Contents/Resources/Packages/XcodeSystemResources.pkg"
pkgutil --check-signature "$pkg" | grep -F 'Status: signed Apple Software'
install -m 600 "$pkg" "$out/XcodeSystemResources.pkg"

cd "$app"
paths=(Contents/Info.plist Contents/version.plist)
for platform in iPhoneOS iPhoneSimulator MacOSX; do
  root="Contents/Developer/Platforms/$platform.platform"
  test -d "$root/Developer/SDKs"
  paths+=("$root/Info.plist" "$root/Developer/SDKs")
  if [[ -d "$root/Library/Application Support" ]]; then
    paths+=("$root/Library/Application Support")
  fi
  for subtree in Library/Frameworks Library/PrivateFrameworks usr/lib; do
    if [[ -d "$root/Developer/$subtree" ]]; then
      paths+=("$root/Developer/$subtree")
    fi
  done
done
agents=Contents/Developer/Platforms/iPhoneSimulator.platform/Developer/Library/Xcode/Agents
test -d "$agents/XCTRunner.app"
paths+=("$agents/XCTRunner.app")
if [[ -f "$agents/xctest" ]]; then
  paths+=("$agents/xctest")
fi
toolchain=Contents/Developer/Toolchains/XcodeDefault.xctoolchain
paths+=("$toolchain/usr/lib/swift")
for subtree in lib/swift_static lib/clang include lib/swift-5.5/iphoneos lib/swift-5.5/iphonesimulator \
  lib/swift-6.2/iphoneos lib/swift-6.2/iphonesimulator lib/swift-5.5/macosx lib/swift-6.2/macosx; do
  if [[ -d "$toolchain/usr/$subtree" ]]; then
    paths+=("$toolchain/usr/$subtree")
  fi
done
if [[ -f "$toolchain/Info.plist" ]]; then
  paths+=("$toolchain/Info.plist")
fi
if [[ -f "$toolchain/usr/bin/swift-plugin-server" ]]; then
  paths+=("$toolchain/usr/bin/swift-plugin-server")
fi

export COPYFILE_DISABLE=1
tar --exclude '*/prebuilt-modules' --exclude '*.dSYM' -cf - "${paths[@]}" |
  zstd -T0 -3 -q -o "$out/xcode-sdk-input.tar.zst"
cd "$out"
shasum -a 256 XcodeSystemResources.pkg > package.sha256
shasum -a 256 xcode-sdk-input.tar.zst > sdk.sha256
test "$(stat -f %z xcode-sdk-input.tar.zst)" -le 2500000000
cat > manifest.json <<EOF
{
  "schema": 1,
  "xcode_version": "$expected_version",
  "xcode_build": "$expected_build",
  "host_arch": "$(uname -m)",
  "xctrunner_included": true,
  "package_sha256": "$(awk '{print $1}' package.sha256)",
  "sdk_sha256": "$(awk '{print $1}' sdk.sha256)",
  "staged_at_utc": "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
}
EOF
cat manifest.json
