#!/usr/bin/env bash
# Capture PassVault's App Store welcome screenshots in x86sim on Linux.
#
#   scripts/capture-ios-store-screenshots.sh <simulator-app> <output-root> <x86sim-device> iphone|ipad
#
# <simulator-app> is the Release iOS Simulator build (build-ios-app.sh store-simulator) and
# <x86sim-device> a booted x86sim device (x86sim-boot.sh with X86SIM_MODEL "iPhone 17 Pro
# Max" or "iPad Pro 13-inch (M5)" and X86SIM_FIDELITY=high, so the frame has native pixels).
# Each locale gets a fresh install launched with simctl-style -AppleLanguages/-AppleLocale
# arguments; the PNGs are flattened to PNG24 and must already have an App Store size.

set -euo pipefail

app_path="${1:-}"
output_root="${2:-}"
device="${3:-${IOS_SCREENSHOT_DEVICE:-}}"
device_class="${4:-iphone}"
bundle_id="${IOS_SCREENSHOT_BUNDLE_ID:-com.passvault.ios}"

if [[ ! -d "$app_path" || -L "$app_path" || -z "$output_root" ||
    ! "$device" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ ||
    ( "$device_class" != iphone && "$device_class" != ipad ) ]]; then
    echo "Usage: $0 <simulator-app> <output-root> <x86sim-device> iphone|ipad" >&2
    exit 2
fi
if [[ ! "$bundle_id" =~ ^[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+$ ||
    -L "$output_root" || ( -e "$output_root" && ! -d "$output_root" ) ]]; then
    echo "The iOS screenshot bundle ID or output path is invalid." >&2
    exit 1
fi
mkdir -p "$output_root"
if find "$output_root" -type l -print -quit | grep -q .; then
    echo "The iOS screenshot output tree contains a symlink." >&2
    exit 1
fi
if command -v magick >/dev/null; then
    imagemagick=(magick)
    identify=(magick identify)
elif command -v convert >/dev/null; then
    imagemagick=(convert)
    identify=(identify)
else
    echo "ImageMagick is required to create store-compatible PNG24 screenshots." >&2
    exit 1
fi
case "$device_class" in
    iphone) accepted_sizes=" 1260x2736 1290x2796 1320x2868 " ;;
    ipad) accepted_sizes=" 2048x2732 2064x2752 " ;;
esac

sim() {
    x86sim --phone "$device" "$@"
}
if ! sim listapps --json >/dev/null 2>&1; then
    echo "The requested x86sim screenshot device is not running." >&2
    exit 1
fi

for locale in en-US ar-SA; do
    locale_root="$output_root/$locale"
    destination="$locale_root/01-welcome-$device_class.png"
    mkdir -p "$locale_root"
    if [[ -e "$destination" || -L "$destination" ]]; then
        echo "Refusing to overwrite an existing iOS store screenshot: $destination" >&2
        exit 1
    fi
    sim terminate "$bundle_id" >/dev/null 2>&1 || true
    sim uninstall "$bundle_id" >/dev/null 2>&1 || true
    sim install "$app_path" >/dev/null
    sim launch "$bundle_id" -AppleLanguages "($locale)" -AppleLocale "${locale/-/_}" >/dev/null
    for _ in $(seq 1 60); do
        sim snapshot --json 2>/dev/null | grep -Fq "\"$bundle_id\"" && break
        sleep 2
    done
    sleep 4
    sim screenshot "$destination" >/dev/null
    "${imagemagick[@]}" "$destination" -alpha off PNG24:"$destination"
    size="$("${identify[@]}" -format '%wx%h' "$destination")"
    if [[ "$accepted_sizes" != *" $size "* ]]; then
        echo "The x86sim $device_class screenshot is ${size}, not an App Store size ($accepted_sizes)." >&2
        exit 1
    fi
done

if cmp -s \
    "$output_root/en-US/01-welcome-$device_class.png" \
    "$output_root/ar-SA/01-welcome-$device_class.png"; then
    echo "iOS locale switching produced identical $device_class screenshots." >&2
    exit 1
fi

echo "Captured the isolated iOS $device_class welcome screen for en-US and ar-SA in x86sim."
