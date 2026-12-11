#!/usr/bin/env bash
# Fetch the kotlin-linux-apple overlay at its pinned commit and verify every used file.
#
#   scripts/apple-linux/fetch-kotlin-linux-apple.sh DEST
#
# DEST/integrations/kotlin-linux-apple is the overlay root (KOTLIN_LINUX_APPLE).
# Files are checked against ci/apple-linux/kotlin-linux-apple.sha256 (paths relative to
# the overlay root); scripts not listed there are deleted before use.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=../../ci/apple-linux/tools.lock
source "$root/ci/apple-linux/tools.lock"
dest=${1:?usage: fetch-kotlin-linux-apple.sh DEST}
[[ "$KOTLIN_LINUX_APPLE_COMMIT" =~ ^[0-9a-f]{40}$ ]]
rm -rf "$dest"
git init -q "$dest"
git -C "$dest" sparse-checkout set --no-cone /integrations/kotlin-linux-apple/ /integrations/option-a/overlay-verification.py
git -C "$dest" fetch -q --depth=1 --filter=blob:none \
  "https://github.com/$KOTLIN_LINUX_APPLE_REPOSITORY.git" "$KOTLIN_LINUX_APPLE_COMMIT"
git -C "$dest" checkout -q --detach FETCH_HEAD
[[ "$(git -C "$dest" rev-parse HEAD)" == "$KOTLIN_LINUX_APPLE_COMMIT" ]]
overlay="$dest/integrations/kotlin-linux-apple"
(cd "$overlay" && sha256sum --quiet -c "$root/ci/apple-linux/kotlin-linux-apple.sha256")
# Only verified files may run.
find "$overlay" -type f | while read -r file; do
  relative=${file#"$overlay/"}
  if ! grep -qF "  $relative" "$root/ci/apple-linux/kotlin-linux-apple.sha256"; then
    rm -f -- "$file"
  fi
done
chmod 755 "$overlay/scripts/native-tool" "$overlay/scripts/"*.sh
echo "kotlin_linux_apple=$KOTLIN_LINUX_APPLE_REPOSITORY@$KOTLIN_LINUX_APPLE_COMMIT verified"
if [[ -n ${GITHUB_ENV:-} ]]; then
  echo "KOTLIN_LINUX_APPLE=$overlay" >> "$GITHUB_ENV"
fi
