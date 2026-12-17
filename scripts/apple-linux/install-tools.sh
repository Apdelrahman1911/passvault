#!/usr/bin/env bash
# Install SHA-256 pinned tools from ci/apple-linux/tools.lock into DEST/bin.
#
#   scripts/apple-linux/install-tools.sh DEST TOOL...
#   TOOL: age | oras | rcodesign | temurin-linux | temurin-mac-aarch64 | temurin-mac-x64
#
# xtool and x86sim come from ios-linux/darwinkit's actions/setup-toolchain (one AppImage).
#
# Temurin JDKs unpack to DEST/temurin-*/ (not on PATH) for the macOS Desktop cross-jlink.
#
# Prints nothing secret. Appends DEST/bin to $GITHUB_PATH when running in Actions.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=../../ci/apple-linux/tools.lock
source "$root/ci/apple-linux/tools.lock"
dest=${1:?usage: install-tools.sh DEST TOOL...}
shift
mkdir -p "$dest/bin" "$dest/downloads"
dest=$(cd "$dest" && pwd)
case "$(uname -s)/$(uname -m)" in
  Linux/x86_64) host=linux-amd64 ;;
  Darwin/arm64) host=darwin-arm64 ;;
  *) echo "Unsupported host $(uname -sm)" >&2; exit 2 ;;
esac

fetch() { # url sha256 output
  curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
    --retry 4 --retry-all-errors --retry-delay 5 --connect-timeout 20 --max-time 900 -o "$3" "$1"
  printf '%s  %s\n' "$2" "$3" | shasum -a 256 -c - >/dev/null
  echo "verified $(basename "$3") sha256=$2"
}

require_linux() {
  [[ $host == linux-amd64 ]] || { echo "$1 is pinned for Linux x86_64 only" >&2; exit 2; }
}

install_one() {
  local tool="$1"
  local stamp="$dest/.verified-$tool"
  local tmpdir="$dest/downloads/$tool"
  mkdir -p "$tmpdir"
  case "$tool" in
    age)
      case $host in linux-amd64) sha=$AGE_LINUX_AMD64_SHA256 ;; *) sha=$AGE_DARWIN_ARM64_SHA256 ;; esac
      if [[ -x "$dest/bin/age" && -x "$dest/bin/age-keygen" && "$(cat "$stamp" 2>/dev/null || true)" == "$sha" ]]; then
        echo "cached age sha256=$sha"
        return 0
      fi
      archive="$tmpdir/age-v$AGE_VERSION-$host.tar.gz"
      fetch "https://github.com/FiloSottile/age/releases/download/v$AGE_VERSION/age-v$AGE_VERSION-$host.tar.gz" \
        "$sha" "$archive"
      tar -xzf "$archive" -C "$tmpdir" age/age age/age-keygen
      install -m 755 "$tmpdir/age/age" "$tmpdir/age/age-keygen" "$dest/bin/"
      printf '%s\n' "$sha" > "$stamp"
      ;;
    oras)
      os_arch=${host/-/_}
      case $host in linux-amd64) sha=$ORAS_LINUX_AMD64_SHA256 ;; *) sha=$ORAS_DARWIN_ARM64_SHA256 ;; esac
      if [[ -x "$dest/bin/oras" && "$(cat "$stamp" 2>/dev/null || true)" == "$sha" ]]; then
        echo "cached oras sha256=$sha"
        return 0
      fi
      archive="$tmpdir/oras_${ORAS_VERSION}_${os_arch}.tar.gz"
      fetch "https://github.com/oras-project/oras/releases/download/v$ORAS_VERSION/oras_${ORAS_VERSION}_${os_arch}.tar.gz" \
        "$sha" "$archive"
      tar -xzf "$archive" -C "$tmpdir" oras
      install -m 755 "$tmpdir/oras" "$dest/bin/oras"
      printf '%s\n' "$sha" > "$stamp"
      ;;
    rcodesign)
      require_linux rcodesign
      if [[ -x "$dest/bin/rcodesign" && "$(cat "$stamp" 2>/dev/null || true)" == "$RCODESIGN_LINUX_AMD64_SHA256" ]]; then
        echo "cached rcodesign sha256=$RCODESIGN_LINUX_AMD64_SHA256"
        return 0
      fi
      name="apple-codesign-$RCODESIGN_VERSION-x86_64-unknown-linux-musl"
      archive="$tmpdir/$name.tar.gz"
      fetch "https://github.com/indygreg/apple-platform-rs/releases/download/apple-codesign%2F$RCODESIGN_VERSION/$name.tar.gz" \
        "$RCODESIGN_LINUX_AMD64_SHA256" "$archive"
      tar -xzf "$archive" -C "$tmpdir" "$name/rcodesign"
      install -m 755 "$tmpdir/$name/rcodesign" "$dest/bin/rcodesign"
      printf '%s\n' "$RCODESIGN_LINUX_AMD64_SHA256" > "$stamp"
      ;;
    temurin-linux|temurin-mac-aarch64|temurin-mac-x64)
      require_linux "$tool"
      case $tool in
        temurin-linux) asset=x64_linux sha=$TEMURIN_LINUX_X64_SHA256 ;;
        temurin-mac-aarch64) asset=aarch64_mac sha=$TEMURIN_MAC_AARCH64_SHA256 ;;
        temurin-mac-x64) asset=x64_mac sha=$TEMURIN_MAC_X64_SHA256 ;;
      esac
      if [[ -d "$dest/$tool" && "$(cat "$stamp" 2>/dev/null || true)" == "$sha" ]]; then
        echo "cached $tool sha256=$sha"
        return 0
      fi
      release=${TEMURIN_RELEASE#jdk-}
      archive="$tmpdir/$tool.tar.gz"
      fetch "https://github.com/adoptium/temurin17-binaries/releases/download/${TEMURIN_RELEASE/+/%2B}/OpenJDK17U-jdk_${asset}_hotspot_${release/+/_}.tar.gz" \
        "$sha" "$archive"
      rm -rf "$dest/$tool"
      mkdir -p "$dest/$tool"
      tar -xzf "$archive" -C "$dest/$tool" --strip-components=1
      rm -f "$archive"
      printf '%s\n' "$sha" > "$stamp"
      ;;
    *) echo "Unknown tool: $tool" >&2; exit 2 ;;
  esac
}

pids=()
for tool in "$@"; do
  install_one "$tool" &
  pids+=($!)
done
for pid in "${pids[@]}"; do
  wait "$pid"
done
rm -rf "$dest/downloads"
if [[ -n ${GITHUB_PATH:-} ]]; then
  echo "$dest/bin" >> "$GITHUB_PATH"
fi
