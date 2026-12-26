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
for attempt in 1 2 3; do
  if git -C "$src" fetch -q --depth=1 --filter=blob:none "https://github.com/$DARWINKIT_REPOSITORY.git" "$DARWINKIT_COMMIT"; then
    break
  fi
  (( attempt < 3 )) || exit 1
  sleep $(( attempt * 5 ))
done
git -C "$src" checkout -q --detach FETCH_HEAD
[[ $(git -C "$src" rev-parse HEAD) == "$DARWINKIT_COMMIT" ]]
pkg="$src/engine/tools/dev/actool"
rm -rf "$dest/libexec" "$dest/lib" "$dest/.static-swift-stdlib" "$dest/.actool-bundle-stamp"
mkdir -p "$dest/bin" "$dest/libexec" "$dest/lib"
swift build --package-path "$pkg" --only-use-versions-from-resolved-file -c release --product actool
bin=$(swift build --package-path "$pkg" -c release --show-bin-path)
install -m755 "$bin/actool" "$dest/libexec/actool"
# Bundle Swift 6.4.3 shared libraries referenced by actool so cached runs can skip
# downloading Swift 6.4.3 without triggering --static-swift-stdlib Foundation bugs.
# The wrapper scopes LD_LIBRARY_PATH strictly to actool so xtool/Gradle stay untouched.
swift_root="$(dirname "$(dirname "$(command -v swift)")")"
while IFS= read -r lib_entry; do
  soname="${lib_entry%%=*}"
  lib_path="${lib_entry#*=}"
  [[ -f "$lib_path" ]] || continue
  if [[ "$lib_path" == "$swift_root"/* ]]; then
    cp -L "$lib_path" "$dest/lib/$soname"
  fi
done < <(ldd "$dest/libexec/actool" | awk '/=> \// { print $1 "=" $3 }')
cat > "$dest/bin/actool" <<'WRAPPER'
#!/usr/bin/env bash
set -euo pipefail
dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
exec env LD_LIBRARY_PATH="$dir/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" "$dir/libexec/actool" "$@"
WRAPPER
chmod 755 "$dest/bin/actool"
if LD_LIBRARY_PATH="$dest/lib" ldd "$dest/libexec/actool" 2>/dev/null | grep -q 'not found'; then
  echo "Bundled actool is missing shared libraries" >&2
  LD_LIBRARY_PATH="$dest/lib" ldd "$dest/libexec/actool" >&2 || true
  exit 1
fi
printf '%s\n' "$DARWINKIT_COMMIT:$SWIFT_VERSION" > "$dest/.actool-bundle-stamp"
rm -rf "$src"
echo "actool=$DARWINKIT_REPOSITORY@$DARWINKIT_COMMIT bundled_libs=$(find "$dest/lib" -maxdepth 1 -type f | wc -l | tr -d ' ')"
if [[ -n ${GITHUB_PATH:-} ]]; then echo "$dest/bin" >> "$GITHUB_PATH"; fi
