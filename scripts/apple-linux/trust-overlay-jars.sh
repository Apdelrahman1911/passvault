#!/usr/bin/env bash
# Trust the two runner-patched Kotlin jars of ONE prepared target in this disposable
# checkout's Gradle dependency verification (never committed; CI checkouts only).
#
#   scripts/apple-linux/trust-overlay-jars.sh TARGET
set -euo pipefail
repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
[[ ${GITHUB_ACTIONS:-} == true ]] || { echo "CI checkouts only" >&2; exit 2; }
: "${APPLE_LINUX_ROOT:?}"
# shellcheck disable=SC1090
source "$APPLE_LINUX_ROOT/env-${1:?TARGET}.sh"
cd "$repo"
git checkout -q -- gradle/verification-metadata.xml
python3 -I "$KOTLIN_LINUX_APPLE/../../qualification/integrations/option-a/overlay-verification.py"
git diff --stat -- gradle/verification-metadata.xml
