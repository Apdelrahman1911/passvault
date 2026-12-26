#!/usr/bin/env bash
# Fetch ios-linux/darwinkit's kotlin-linux-apple overlay at DARWINKIT_COMMIT and verify
# every used file.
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
[[ "$DARWINKIT_COMMIT" =~ ^[0-9a-f]{40}$ ]]
overlay="$dest/integrations/kotlin-linux-apple"
if [[ -d "$overlay" ]] && (cd "$overlay" && sha256sum --quiet -c "$root/ci/apple-linux/kotlin-linux-apple.sha256" 2>/dev/null); then
  chmod 755 "$overlay/scripts/native-tool" "$overlay/scripts/"*.sh
  echo "kotlin_linux_apple=$DARWINKIT_REPOSITORY@$DARWINKIT_COMMIT verified (cached)"
else
  rm -rf "$dest"
  git init -q "$dest"
  git -C "$dest" sparse-checkout set --no-cone /integrations/kotlin-linux-apple/ \
    /qualification/integrations/option-a/overlay-verification.py
  for attempt in 1 2 3; do
    if git -C "$dest" fetch -q --depth=1 --filter=blob:none \
      "https://github.com/$DARWINKIT_REPOSITORY.git" "$DARWINKIT_COMMIT"; then
      break
    fi
    (( attempt < 3 )) || exit 1
    sleep $(( attempt * 5 ))
  done
  git -C "$dest" checkout -q --detach FETCH_HEAD
  [[ "$(git -C "$dest" rev-parse HEAD)" == "$DARWINKIT_COMMIT" ]]
  (cd "$overlay" && sha256sum --quiet -c "$root/ci/apple-linux/kotlin-linux-apple.sha256")
  # Only verified files may run.
  manifest_paths=$(awk '{ print $2 }' "$root/ci/apple-linux/kotlin-linux-apple.sha256")
  find "$overlay" -type f | while IFS= read -r file; do
    relative=${file#"$overlay/"}
    if ! printf '%s\n' "$manifest_paths" | grep -qxF "$relative"; then
      rm -f -- "$file"
    fi
  done
  chmod 755 "$overlay/scripts/native-tool" "$overlay/scripts/"*.sh
  echo "kotlin_linux_apple=$DARWINKIT_REPOSITORY@$DARWINKIT_COMMIT verified"
fi
if [[ -n ${GITHUB_ENV:-} ]]; then
  echo "KOTLIN_LINUX_APPLE=$overlay" >> "$GITHUB_ENV"
  # scripts/sdk.py accepts any well-formed SDK version unless pinned.
  echo "EXPECTED_SDK_VERSION=$APPLE_SDK_VERSION" >> "$GITHUB_ENV"
fi
