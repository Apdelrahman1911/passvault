#!/usr/bin/env bash
# Pull, authenticate, decrypt and unpack the private Apple input store on ubuntu-24.04.
#
#   GH_TOKEN=${{ github.token }} APPLE_INPUTS_AGE_IDENTITY=${{ secrets.APPLE_INPUTS_AGE_IDENTITY }} \
#     scripts/apple-linux/fetch-apple-inputs.sh DEST [sdk|macos-sdk] [toolchain] [simulator-resources]
#
# DEST/xcode-sdk-input.tar.zst        verified Xcode.app-rooted SDK archive (with "sdk"), the
#                                     xcode_sdk_url input (file://) of ios-linux/darwinkit's
#                                     actions/setup-apple-sdk (sdk_mode xcode-archive)
# DEST/macosx-sdk.tar.zst             only MacOSX<ver>.sdk at the archive root (with "macos-sdk",
#                                     for jobs without xtool): setup-apple-sdk's direct-layout
#                                     search stops at depth 6 and misses the SDK at depth 7 of an
#                                     Xcode.app-rooted archive (https://github.com/ios-linux/darwinkit/issues/3)
# DEST/Xcode.app/.../XcodeDefault.xctoolchain/usr
#                                     the authorized toolchain view for the kotlin-linux-apple
#                                     overlay (with "toolchain"; implies "sdk")
# DEST/XcodeSystemResources.pkg       x86sim support package (with "simulator-resources")
# Exports APPLE_XCODE_SDK_ARCHIVE / APPLE_XCODE_TOOLCHAIN_USR / APPLE_SYSTEM_RESOURCES_PKG to
# $GITHUB_ENV when present.
# Requires age and oras on PATH (scripts/apple-linux/install-tools.sh DEST age oras).
set -euo pipefail
umask 077

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=../../ci/apple-linux/inputs.lock
source "$root/ci/apple-linux/inputs.lock"
dest=${1:?usage: fetch-apple-inputs.sh DEST [sdk|macos-sdk] [toolchain] [simulator-resources]}
shift
want_sdk=false
want_toolchain=false
want_macos_only=false
want_resources=false
for part in "${@:-sdk}"; do
  case "$part" in
    sdk) want_sdk=true ;;
    toolchain) want_sdk=true want_toolchain=true ;;
    macos-sdk) want_sdk=true want_macos_only=true ;;
    simulator-resources) want_resources=true ;;
    *) echo "Unknown part $part" >&2; exit 2 ;;
  esac
done

if [[ -z ${APPLE_INPUTS_AGE_IDENTITY:-} ]]; then
  echo '::error::APPLE_INPUTS_AGE_IDENTITY is unavailable (fork pull requests do not receive secrets). Apple jobs require a same-repository branch.' >&2
  exit 78
fi
: "${GH_TOKEN:?GH_TOKEN with packages:read is required}"
[[ "$APPLE_INPUTS_REF" =~ ^ghcr\.io/[a-z0-9._-]+/[a-z0-9._-]+@sha256:[0-9a-f]{64}$ ]]

mkdir -p "$dest"
dest=$(cd "$dest" && pwd)
work=$(mktemp -d "$dest/.receive.XXXXXX")
cleanup() { rm -rf -- "$work"; }
trap cleanup EXIT
printf '%s\n' "$APPLE_INPUTS_AGE_IDENTITY" > "$work/identity.txt"
unset APPLE_INPUTS_AGE_IDENTITY

start=$(date +%s)
printf '%s' "$GH_TOKEN" | oras login --registry-config "$work/registry.json" \
  --username "${GITHUB_ACTOR:-oauth2}" --password-stdin ghcr.io >/dev/null
unset GH_TOKEN
oras pull --registry-config "$work/registry.json" --no-tty --output "$work" "$APPLE_INPUTS_REF" >/dev/null
rm -f "$work/registry.json"
printf '%s  %s\n' "$APPLE_INPUTS_CIPHERTEXT_SHA256" "$work/apple-inputs.zip.age" | sha256sum -c - >/dev/null
if ! age --decrypt --identity "$work/identity.txt" --output "$work/apple-inputs.zip" "$work/apple-inputs.zip.age"; then
  echo '::error::Apple input authentication/decryption failed.' >&2
  exit 74
fi
rm -f "$work/identity.txt" "$work/apple-inputs.zip.age"

members=(manifest.json)
$want_sdk && members+=(xcode-sdk-input.tar.zst sdk.sha256)
$want_resources && members+=(XcodeSystemResources.pkg package.sha256)
(cd "$work" && unzip -q apple-inputs.zip "${members[@]}" && rm apple-inputs.zip)
python3 -I - "$work/manifest.json" "$APPLE_INPUTS_SDK_SHA256" "$APPLE_INPUTS_PACKAGE_SHA256" \
  "$APPLE_INPUTS_XCODE_VERSION" "$APPLE_INPUTS_XCODE_BUILD" <<'PY'
import json, sys
manifest = json.load(open(sys.argv[1]))
expected = dict(sdk_sha256=sys.argv[2], package_sha256=sys.argv[3],
                xcode_version=sys.argv[4], xcode_build=sys.argv[5])
for key, value in expected.items():
    if manifest.get(key) != value:
        sys.exit(f"Apple input manifest mismatch for {key}")
if manifest.get("xctrunner_included") is not True:
    sys.exit("Apple input store lacks XCTRunner.app")
PY

if $want_sdk; then
  grep -Ex '[0-9a-f]{64}  (\./)?xcode-sdk-input\.tar\.zst' "$work/sdk.sha256" | (cd "$work" && sha256sum -c - >/dev/null)
  printf '%s  %s\n' "$APPLE_INPUTS_SDK_SHA256" "$work/xcode-sdk-input.tar.zst" | sha256sum -c - >/dev/null
  mv "$work/xcode-sdk-input.tar.zst" "$dest/xcode-sdk-input.tar.zst"
  archive="$dest/xcode-sdk-input.tar.zst"
  if $want_macos_only; then
    # Workaround for https://github.com/ios-linux/darwinkit/issues/3 (see header).
    # The harvest stores headers shared between SDKs as hard links into iPhoneOS.sdk, so
    # extract every platform's SDKs (link targets included) and repack only MacOSX.
    platforms=Contents/Developer/Platforms
    sdks=$platforms/MacOSX.platform/Developer/SDKs
    mkdir "$work/macos"
    tar --warning=no-unknown-keyword --zstd -xf "$archive" -C "$work/macos" "$platforms"
    rm -f "$archive"
    find "$work/macos/$sdks" -mindepth 1 -maxdepth 1 -name 'MacOSX*.sdk' ! -type l -print -quit | grep -q .
    # --mode=u+w: darwinkit rewrites .tbd stubs in place (https://github.com/ios-linux/darwinkit/issues/6).
    tar -C "$work/macos/$sdks" --mode=u+w -cf - . | zstd -T0 -3 -q -o "$dest/macosx-sdk.tar.zst"
    rm -rf "$work/macos"
    archive="$dest/macosx-sdk.tar.zst"
  else
    # Xcode's SDK files are read-only, and darwinkit's setup-apple-sdk rewrites .tbd stubs in place
    # after xtool copies them (https://github.com/ios-linux/darwinkit/issues/6). Add u+w as a stream.
    zstd -dc -q "$archive" | python3 -I "$root/scripts/apple-linux/tar-user-writable.py" |
      zstd -T0 -3 -q -o "$archive.writable"
    mv -f -- "$archive.writable" "$archive"
  fi
  [[ -n ${GITHUB_ENV:-} ]] && echo "APPLE_XCODE_SDK_ARCHIVE=$archive" >> "$GITHUB_ENV"
  if $want_toolchain; then
    toolchain=Contents/Developer/Toolchains/XcodeDefault.xctoolchain/usr
    rm -rf "$dest/Xcode.app"
    mkdir "$dest/Xcode.app"
    tar --warning=no-unknown-keyword --zstd -xf "$dest/xcode-sdk-input.tar.zst" -C "$dest/Xcode.app" "$toolchain"
    test -d "$dest/Xcode.app/$toolchain/lib/swift"
    [[ -n ${GITHUB_ENV:-} ]] && echo "APPLE_XCODE_TOOLCHAIN_USR=$dest/Xcode.app/$toolchain" >> "$GITHUB_ENV"
  fi
fi
if $want_resources; then
  grep -Ex '[0-9a-f]{64}  (\./)?XcodeSystemResources\.pkg' "$work/package.sha256" | (cd "$work" && sha256sum -c - >/dev/null)
  mv "$work/XcodeSystemResources.pkg" "$dest/XcodeSystemResources.pkg"
  [[ -n ${GITHUB_ENV:-} ]] && echo "APPLE_SYSTEM_RESOURCES_PKG=$dest/XcodeSystemResources.pkg" >> "$GITHUB_ENV"
fi
echo "apple_inputs_ref=$APPLE_INPUTS_REF xcode=$APPLE_INPUTS_XCODE_VERSION($APPLE_INPUTS_XCODE_BUILD) receive_seconds=$(( $(date +%s) - start ))"
