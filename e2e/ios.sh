#!/usr/bin/env bash
set -euo pipefail
work="$RUNNER_TEMP/pv-ios"
mkdir -p "$work/axe"
asset=AXe-macOS-v2.1.1-universal.tar.gz
curl -fsSL --retry 3 "https://github.com/cameroncooke/AXe/releases/download/v2.1.1/$asset" -o "$work/$asset"
echo "8788838b1b32059d143cf06541b72fcaead85c16274457cdbff086510a5b17fa  $work/$asset" | shasum -a 256 -c -
tar -xzf "$work/$asset" -C "$work/axe"
axe=$(find "$work/axe" -name axe -type f -print -quit)
test -x "$axe"
# Create a fresh data container including a fresh simulated keychain.
device=$(xcrun simctl list devices available -j | python -c '
import json, sys, subprocess
devices = json.load(sys.stdin)["devices"]
runtime, phone = next((runtime, phone) for runtime in reversed(sorted(devices))
                      if ".iOS-" in runtime for phone in devices[runtime]
                      if phone["name"].startswith("iPhone"))
print(subprocess.check_output(["xcrun", "simctl", "create", "PassVaultUI",
                               phone["deviceTypeIdentifier"], runtime], text=True).strip())')
xcrun simctl bootstatus "$device" -b
xcrun simctl spawn "$device" defaults write com.apple.Accessibility ApplicationAccessibilityEnabled -bool true
open -a Simulator --args -CurrentDeviceUDID "$device"
xcodebuild build-for-testing -project .ui-driver/ios_xctest/UitaXCTestRunner.xcodeproj \
  -scheme UitaRunnerUITests -configuration Release -destination "id=$device" \
  -derivedDataPath "$work/xctest" CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO
runner=$(find "$work/xctest/Build/Products" -name '*.xctestrun' -print -quit)
test -f "$runner"
{
  echo "AXE_DEVICE=$device"
  echo "AXE_BINARY=$axe"
  echo "XCTEST_RUN=$runner"
} >> "$GITHUB_ENV"
