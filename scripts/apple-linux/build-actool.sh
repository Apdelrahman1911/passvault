#!/usr/bin/env bash
# Build x86sim's actool (asset catalog compiler used by xtool) from the pinned source.
#
#   scripts/apple-linux/build-actool.sh DEST
#
# Installs DEST/bin/actool as a host-library wrapper (xtool runs it from its AppImage
# environment) and appends DEST/bin to GITHUB_PATH. Requires Swift 6.4.3 on PATH.
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=../../ci/apple-linux/tools.lock
source "$root/ci/apple-linux/tools.lock"
dest=${1:?usage: build-actool.sh DEST}
[[ $X86SIM_SOURCE_COMMIT =~ ^[0-9a-f]{40}$ ]]
mkdir -p "$dest/bin"
dest=$(cd "$dest" && pwd)
src="$dest/x86sim-src"
rm -rf "$src"
git init -q "$src"
git -C "$src" sparse-checkout set --no-cone /tools/dev/actool/
git -C "$src" fetch -q --depth=1 --filter=blob:none https://github.com/ios-linux/x86sim.git "$X86SIM_SOURCE_COMMIT"
git -C "$src" checkout -q --detach FETCH_HEAD
[[ $(git -C "$src" rev-parse HEAD) == "$X86SIM_SOURCE_COMMIT" ]]
pkg="$src/tools/dev/actool"
swift build --package-path "$pkg" --only-use-versions-from-resolved-file -c release --product actool
bin=$(swift build --package-path "$pkg" -c release --show-bin-path)
install -m755 "$bin/actool" "$dest/actool"
{
  echo '#!/usr/bin/env bash'
  echo 'if [[ -v PASSVAULT_HOST_LD_LIBRARY_PATH ]]; then'
  echo '  if [[ -n $PASSVAULT_HOST_LD_LIBRARY_PATH ]]; then export LD_LIBRARY_PATH="$PASSVAULT_HOST_LD_LIBRARY_PATH"; else unset LD_LIBRARY_PATH; fi'
  echo 'fi'
  printf 'exec %q "$@"\n' "$dest/actool"
} > "$dest/bin/actool"
chmod 755 "$dest/bin/actool"
rm -rf "$src"
echo "actool=ios-linux/x86sim@$X86SIM_SOURCE_COMMIT"
if [[ -n ${GITHUB_PATH:-} ]]; then echo "$dest/bin" >> "$GITHUB_PATH"; fi
