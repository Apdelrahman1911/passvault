#!/usr/bin/env bash
# Encrypt harvested Apple inputs to the repository age recipient and push the ciphertext
# to a PRIVATE GHCR package. Used only for (re)staging; see docs/APPLE_ON_LINUX_CI.md.
#
#   GH_TOKEN=... scripts/apple-linux/publish-apple-inputs.sh INPUT_DIR GHCR_REPOSITORY TAG
#   e.g. INPUT_DIR from harvest-xcode-inputs.sh, GHCR_REPOSITORY=ghcr.io/owner/passvault-apple-inputs
#
# Never adds org.opencontainers.image.source or any other repository-linking annotation:
# a package linked to this public repository could otherwise inherit public visibility.
# Fails closed unless anonymous pulls are refused (HTTP 401/403) before and after upload.
set -euo pipefail
umask 077

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
input=${1:?INPUT_DIR}
repository=${2:?GHCR_REPOSITORY}
tag=${3:?TAG}
: "${GH_TOKEN:?GH_TOKEN with packages:write is required}"
[[ "$repository" =~ ^ghcr\.io/[a-z0-9._-]+/[a-z0-9._-]+$ ]]
[[ "$tag" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]]
recipient=$(tr -d '\r\n' < "$root/ci/apple-linux/age-recipient.txt")
[[ "$recipient" =~ ^age1[a-z0-9]+$ ]]
for file in xcode-sdk-input.tar.zst sdk.sha256 XcodeSystemResources.pkg package.sha256 manifest.json; do
  test -s "$input/$file"
done
(cd "$input" && shasum -a 256 -c sdk.sha256 package.sha256)

assert_denied() { bash "$root/scripts/apple-linux/assert-ghcr-anonymous-denied.sh" "$1"; }
package=${repository##*/}
owner=${repository#ghcr.io/}; owner=${owner%%/*}
check_visibility() {
  local visibility
  if visibility=$(gh api "users/$owner/packages/container/$package" --jq .visibility 2>/dev/null) ||
     visibility=$(gh api "orgs/$owner/packages/container/$package" --jq .visibility 2>/dev/null); then
    echo "package_visibility=$visibility"
    [[ "$visibility" == private ]]
  else
    echo 'package_visibility=unreadable-with-GITHUB_TOKEN (relying on anonymous-denial proof)'
  fi
}

work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/apple-inputs-publish.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
registry="$work/registry.json"
printf '%s' "$GH_TOKEN" | oras login --registry-config "$registry" --username "${GITHUB_ACTOR:-oauth2}" \
  --password-stdin ghcr.io >/dev/null

echo '== Before upload'
assert_denied "$repository:$tag"

# Probe: create/refresh the package with harmless content, then prove it is private
# before any ciphertext is uploaded.
printf 'PassVault Apple input store visibility probe %s\n' "${GITHUB_RUN_ID:-manual}" > "$work/probe.txt"
(cd "$work" && oras push --registry-config "$registry" --no-tty \
  --artifact-type application/vnd.passvault.apple-inputs.probe.v1 \
  "$repository:probe" probe.txt:text/plain >/dev/null)
check_visibility
assert_denied "$repository:probe"

(cd "$input" && zip -q -0 - xcode-sdk-input.tar.zst sdk.sha256 XcodeSystemResources.pkg package.sha256 manifest.json) |
  age --encrypt --recipient "$recipient" --output "$work/apple-inputs.zip.age"
ciphertext_sha256=$(shasum -a 256 "$work/apple-inputs.zip.age" | cut -d' ' -f1)
(cd "$work" && oras push --registry-config "$registry" --no-tty \
  --artifact-type application/vnd.passvault.apple-inputs.encrypted.v1 \
  "$repository:$tag" apple-inputs.zip.age:application/octet-stream >/dev/null)
digest=$(oras resolve --registry-config "$registry" "$repository:$tag")
[[ "$digest" =~ ^sha256:[0-9a-f]{64}$ ]]

echo '== After upload'
check_visibility
assert_denied "$repository:$tag"
assert_denied "$repository@$digest"

manifest_sha256=$(python3 -I -c 'import json,sys; m=json.load(open(sys.argv[1])); print(m["sdk_sha256"], m["package_sha256"], m["xcode_version"], m["xcode_build"])' "$input/manifest.json")
read -r sdk_sha package_sha xcode_version xcode_build <<< "$manifest_sha256"
lock="$work/inputs.lock"
cat > "$lock" <<EOF
# Encrypted private Apple input store (see docs/APPLE_ON_LINUX_CI.md). Ciphertext only;
# decryptable with the APPLE_INPUTS_AGE_IDENTITY Actions secret.
APPLE_INPUTS_REF=$repository@$digest
APPLE_INPUTS_TAG=$tag
APPLE_INPUTS_CIPHERTEXT_SHA256=$ciphertext_sha256
APPLE_INPUTS_SDK_SHA256=$sdk_sha
APPLE_INPUTS_PACKAGE_SHA256=$package_sha
APPLE_INPUTS_XCODE_VERSION=$xcode_version
APPLE_INPUTS_XCODE_BUILD=$xcode_build
EOF
cat "$lock"
if [[ -n ${GITHUB_STEP_SUMMARY:-} ]]; then
  { echo '### Private Apple input store'; echo '```'; cat "$lock"; echo '```'; } >> "$GITHUB_STEP_SUMMARY"
fi
if [[ -n ${PUBLISH_LOCK_OUT:-} ]]; then
  install -m 644 "$lock" "$PUBLISH_LOCK_OUT"
fi
