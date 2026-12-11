#!/usr/bin/env bash
# Install SHA-256 pinned tools from ci/apple-linux/tools.lock into DEST/bin.
#
#   scripts/apple-linux/install-tools.sh DEST TOOL...
#   TOOL: age | oras | xtool | x86sim | rcodesign | temurin-linux | temurin-mac-aarch64 | temurin-mac-x64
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

extract_appimage() { # appimage dir
  local offset
  offset=$(python3 -I - "$1" <<'PY'
import struct, sys
with open(sys.argv[1], "rb") as handle:
    header = handle.read(64)
if header[:4] != b"\x7fELF" or header[4] != 2:
    sys.exit("not a 64-bit ELF AppImage")
shoff, = struct.unpack_from("<Q", header, 0x28)
shentsize, shnum = struct.unpack_from("<HH", header, 0x3A)
print(shoff + shentsize * shnum)
PY
)
  unsquashfs -no-progress -offset "$offset" -d "$2" "$1" >/dev/null
}

for tool in "$@"; do
  case "$tool" in
    age)
      case $host in linux-amd64) sha=$AGE_LINUX_AMD64_SHA256 ;; *) sha=$AGE_DARWIN_ARM64_SHA256 ;; esac
      archive="$dest/downloads/age-v$AGE_VERSION-$host.tar.gz"
      fetch "https://github.com/FiloSottile/age/releases/download/v$AGE_VERSION/age-v$AGE_VERSION-$host.tar.gz" \
        "$sha" "$archive"
      tar -xzf "$archive" -C "$dest/downloads" age/age age/age-keygen
      install -m 755 "$dest/downloads/age/age" "$dest/downloads/age/age-keygen" "$dest/bin/"
      ;;
    oras)
      os_arch=${host/-/_}
      case $host in linux-amd64) sha=$ORAS_LINUX_AMD64_SHA256 ;; *) sha=$ORAS_DARWIN_ARM64_SHA256 ;; esac
      archive="$dest/downloads/oras_${ORAS_VERSION}_${os_arch}.tar.gz"
      fetch "https://github.com/oras-project/oras/releases/download/v$ORAS_VERSION/oras_${ORAS_VERSION}_${os_arch}.tar.gz" \
        "$sha" "$archive"
      tar -xzf "$archive" -C "$dest/downloads" oras
      install -m 755 "$dest/downloads/oras" "$dest/bin/oras"
      ;;
    xtool)
      require_linux xtool
      image="$dest/downloads/$XTOOL_APPIMAGE"
      fetch "https://github.com/ios-linux/ios-on-linux/releases/download/$XTOOL_RELEASE_TAG/$XTOOL_APPIMAGE" \
        "$XTOOL_SHA256" "$image"
      rm -rf "$dest/xtool"
      extract_appimage "$image" "$dest/xtool"
      rm -f "$image"
      # xtool runs with its AppImage libraries; children (git, curl, Gradle) get the host's.
      cat > "$dest/bin/xtool" <<WRAPPER
#!/usr/bin/env bash
export PASSVAULT_HOST_LD_LIBRARY_PATH="\${LD_LIBRARY_PATH:-}"
export LD_LIBRARY_PATH="$dest/xtool/usr/lib\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}"
exec "$dest/xtool/usr/bin/xtool" "\$@"
WRAPPER
      chmod 755 "$dest/bin/xtool"
      # Keep xtool's bundled libnghttp2 out of child git/curl HTTPS calls.
      for host_tool in git curl; do
        printf '#!/usr/bin/env bash\nif [[ -v PASSVAULT_HOST_LD_LIBRARY_PATH ]]; then export LD_LIBRARY_PATH="$PASSVAULT_HOST_LD_LIBRARY_PATH"; fi\nexec /usr/bin/%s "$@"\n' \
          "$host_tool" > "$dest/bin/$host_tool"
        chmod 755 "$dest/bin/$host_tool"
      done
      ;;
    x86sim)
      require_linux x86sim
      image="$dest/downloads/$X86SIM_APPIMAGE"
      fetch "https://github.com/ios-linux/ios-on-linux/releases/download/$X86SIM_RELEASE_TAG/$X86SIM_APPIMAGE" \
        "$X86SIM_SHA256" "$image"
      rm -rf "$dest/x86sim"
      extract_appimage "$image" "$dest/x86sim"
      rm -f "$image"
      cat > "$dest/bin/x86sim" <<WRAPPER
#!/usr/bin/env bash
if [[ -v PASSVAULT_HOST_LD_LIBRARY_PATH ]]; then export LD_LIBRARY_PATH="\$PASSVAULT_HOST_LD_LIBRARY_PATH"; fi
exec "$dest/x86sim/AppRun" x86sim "\$@"
WRAPPER
      chmod 755 "$dest/bin/x86sim"
      ;;
    rcodesign)
      require_linux rcodesign
      name="apple-codesign-$RCODESIGN_VERSION-x86_64-unknown-linux-musl"
      archive="$dest/downloads/$name.tar.gz"
      fetch "https://github.com/indygreg/apple-platform-rs/releases/download/apple-codesign%2F$RCODESIGN_VERSION/$name.tar.gz" \
        "$RCODESIGN_LINUX_AMD64_SHA256" "$archive"
      tar -xzf "$archive" -C "$dest/downloads" "$name/rcodesign"
      install -m 755 "$dest/downloads/$name/rcodesign" "$dest/bin/rcodesign"
      ;;
    temurin-linux|temurin-mac-aarch64|temurin-mac-x64)
      require_linux "$tool"
      case $tool in
        temurin-linux) asset=x64_linux sha=$TEMURIN_LINUX_X64_SHA256 ;;
        temurin-mac-aarch64) asset=aarch64_mac sha=$TEMURIN_MAC_AARCH64_SHA256 ;;
        temurin-mac-x64) asset=x64_mac sha=$TEMURIN_MAC_X64_SHA256 ;;
      esac
      release=${TEMURIN_RELEASE#jdk-}
      archive="$dest/downloads/$tool.tar.gz"
      fetch "https://github.com/adoptium/temurin17-binaries/releases/download/${TEMURIN_RELEASE/+/%2B}/OpenJDK17U-jdk_${asset}_hotspot_${release/+/_}.tar.gz" \
        "$sha" "$archive"
      rm -rf "$dest/$tool"
      mkdir -p "$dest/$tool"
      tar -xzf "$archive" -C "$dest/$tool" --strip-components=1
      rm -f "$archive"
      ;;
    *) echo "Unknown tool: $tool" >&2; exit 2 ;;
  esac
done
rm -rf "$dest/downloads"
if [[ -n ${GITHUB_PATH:-} ]]; then
  echo "$dest/bin" >> "$GITHUB_PATH"
fi
