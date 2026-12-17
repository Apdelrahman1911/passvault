#!/usr/bin/env bash
# Build darwinkit's actool (asset catalog compiler used by xtool) from the pinned source.
#
#   scripts/apple-linux/build-actool.sh DEST
#
# Source: ios-linux/darwinkit engine/tools/dev/actool at DARWINKIT_COMMIT (tools.lock).
# Installs DEST/bin/actool and appends DEST/bin to GITHUB_PATH. Requires Swift 6.4.3 on PATH.
# darwinkit's xtool keeps LD_LIBRARY_PATH untouched, so actool needs no library wrapper.
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=../../ci/apple-linux/tools.lock
source "$root/ci/apple-linux/tools.lock"
dest=${1:?usage: build-actool.sh DEST}
[[ $DARWINKIT_COMMIT =~ ^[0-9a-f]{40}$ ]]
mkdir -p "$dest/bin"
dest=$(cd "$dest" && pwd)
src="$dest/darwinkit-src"
rm -rf "$src"
git init -q "$src"
git -C "$src" sparse-checkout set --no-cone /engine/tools/dev/actool/
git -C "$src" fetch -q --depth=1 --filter=blob:none "https://github.com/$DARWINKIT_REPOSITORY.git" "$DARWINKIT_COMMIT"
git -C "$src" checkout -q --detach FETCH_HEAD
[[ $(git -C "$src" rev-parse HEAD) == "$DARWINKIT_COMMIT" ]]
pkg="$src/engine/tools/dev/actool"
rm -f "$dest/.static-swift-stdlib"
if swift build --package-path "$pkg" --only-use-versions-from-resolved-file -c release --static-swift-stdlib --product actool; then
  bin=$(swift build --package-path "$pkg" -c release --static-swift-stdlib --show-bin-path)
  install -m755 "$bin/actool" "$dest/bin/actool"
  if ! ldd "$dest/bin/actool" 2>/dev/null | grep -qE 'libswift|not found'; then
    printf '%s\n' "$DARWINKIT_COMMIT:$SWIFT_VERSION" > "$dest/.static-swift-stdlib"
  fi
else
  swift build --package-path "$pkg" --only-use-versions-from-resolved-file -c release --product actool
  bin=$(swift build --package-path "$pkg" -c release --show-bin-path)
  install -m755 "$bin/actool" "$dest/bin/actool"
fi
rm -rf "$src"
echo "actool=$DARWINKIT_REPOSITORY@$DARWINKIT_COMMIT static_swift=$([[ -f "$dest/.static-swift-stdlib" ]] && echo true || echo false)"
if [[ -n ${GITHUB_PATH:-} ]]; then echo "$dest/bin" >> "$GITHUB_PATH"; fi
