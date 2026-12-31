#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

fail() {
    printf 'Documentation parity: %s\n' "$*" >&2
    exit 1
}

database=core/database/src/commonMain/kotlin/com/passvault/core/database/VaultDatabase.kt
schema=$(sed -nE 's/^[[:space:]]*version[[:space:]]*=[[:space:]]*([0-9]+),[[:space:]]*$/\1/p' "$database")
[[ $schema =~ ^[0-9]+$ ]] || fail "expected one Room schema version in $database"

for doc in docs/MIGRATION_AND_COMPATIBILITY.md RELEASE_CHECKLIST.md; do
    declared_schema=$(sed -nE 's/.*The current Room schema is v([0-9]+)\..*/\1/p' "$doc")
    [[ $declared_schema == "$schema" ]] || fail "$doc must declare current Room schema v$schema"
done

launchers=$(sed -nE 's/^[[:space:]]*applicationName[[:space:]]*=[[:space:]]*"([^"]+)".*$/\1/p' app-cli/build.gradle.kts)
launcher_list_pattern=$'^[a-zA-Z0-9_-]+\n[a-zA-Z0-9_-]+\n[a-zA-Z0-9_-]+$'
[[ $launchers =~ $launcher_list_pattern ]] || fail "expected three launcher names in app-cli/build.gradle.kts"
expected_launchers=$(printf '%s\n' "$launchers" | LC_ALL=C sort)

for doc in app-cli/README.md docs/DEVELOPER_TOOLS.md; do
    declared_launchers=$(awk -F '`' '/^The CLI launchers are `[^`]+`, `[^`]+` and `[^`]+`\./ { print $2; print $4; print $6 }' "$doc" | LC_ALL=C sort)
    [[ $declared_launchers == "$expected_launchers" ]] || fail "$doc must declare all Gradle launcher names"
done

workflow=.github/workflows/ui-e2e-tests.yml
checkout_pin=$(awk '
    $1 == "repository:" && $2 == "ui-test-actions/ui-test-actions" {
        if (getline && $1 == "ref:" && $3 == "#") print $2, $4
    }
' "$workflow")
action_pin=$(sed -nE 's/^[[:space:]]*- uses: ui-test-actions\/ui-test-actions@([a-f0-9]+)[[:space:]]+# (v[0-9]+\.[0-9]+\.[0-9]+)[[:space:]]*$/\1 \2/p' "$workflow")
[[ $action_pin =~ ^[a-f0-9]{40}\ v[0-9]+\.[0-9]+\.[0-9]+$ && $checkout_pin == "$action_pin" ]] ||
    fail "$workflow must pin the driver checkout and action to the same SHA and version"

read -r ui_sha ui_tag <<<"$action_pin"
for other_wf in .github/workflows/visual-gallery.yml .github/workflows/ios-direct-install.yml; do
    other_checkout=$(awk '
        $1 == "repository:" && $2 == "ui-test-actions/ui-test-actions" {
            if (getline && $1 == "ref:" && $3 == "#") print $2, $4
        }
    ' "$other_wf")
    [[ $other_checkout == "$action_pin" ]] || fail "$other_wf ui-test-actions checkout must match $action_pin"
    if grep -q 'uses: ui-test-actions/ui-test-actions@' "$other_wf"; then
        other_action=$(sed -nE 's/^[[:space:]]*- uses: ui-test-actions\/ui-test-actions@([a-f0-9]+)[[:space:]]+# (v[0-9]+\.[0-9]+\.[0-9]+)[[:space:]]*$/\1 \2/p' "$other_wf")
        [[ $other_action == "$action_pin" ]] || fail "$other_wf ui-test-actions action must match $action_pin"
    fi
done

documented_pin=$(sed -nE 's/^The native UI workflow pins `ui-test-actions` to `([^`]+)` \(`([^`]+)`\)\.$/\2 \1/p' docs/TESTING.md)
[[ $documented_pin == "$action_pin" ]] || fail "docs/TESTING.md must match the ui-test-actions SHA and version in $workflow"
grep -Fq "\`ui-test-actions\` | \`$ui_tag\` (\`${ui_sha:0:8}\`)" docs/APPLE_ON_LINUX_CI.md ||
    fail "docs/APPLE_ON_LINUX_CI.md must match ui-test-actions $ui_tag (${ui_sha:0:8})"

# shellcheck source=../ci/apple-linux/tools.lock
source ci/apple-linux/tools.lock
[[ $DARWINKIT_COMMIT =~ ^[0-9a-f]{40}$ ]] || fail "tools.lock DARWINKIT_COMMIT must be a 40-char SHA"
dk_short=${DARWINKIT_COMMIT:0:8}
dk_sha_short="${DARWINKIT_SHA256:0:8}…${DARWINKIT_SHA256: -4}"
for dk_file in .github/actions/apple-linux-setup/action.yml .github/workflows/ci.yml .github/workflows/testing-release.yml .github/workflows/release.yml; do
    grep -Fq "ios-linux/darwinkit/actions/" "$dk_file" || fail "$dk_file missing darwinkit action reference"
    if grep -E 'ios-linux/darwinkit/actions/[^@]+@' "$dk_file" | grep -Fvq "@$DARWINKIT_COMMIT # $DARWINKIT_RELEASE_TAG"; then
        fail "$dk_file has a darwinkit action pin that does not match $DARWINKIT_COMMIT ($DARWINKIT_RELEASE_TAG)"
    fi
done
grep -Fq "darwinkit_release_url: https://github.com/ios-linux/darwinkit/releases/download/$DARWINKIT_RELEASE_TAG" .github/actions/apple-linux-setup/action.yml ||
    fail "apple-linux-setup darwinkit_release_url must match $DARWINKIT_RELEASE_TAG"
grep -Fq "darwinkit_appimage_name: $DARWINKIT_APPIMAGE" .github/actions/apple-linux-setup/action.yml ||
    fail "apple-linux-setup darwinkit_appimage_name must match $DARWINKIT_APPIMAGE"
grep -Fq "darwinkit_sha256: $DARWINKIT_SHA256" .github/actions/apple-linux-setup/action.yml ||
    fail "apple-linux-setup darwinkit_sha256 must match $DARWINKIT_SHA256"
grep -Fq "\`ios-linux/darwinkit@$dk_short\` ($DARWINKIT_RELEASE_TAG)" docs/APPLE_ON_LINUX_CI.md ||
    fail "docs/APPLE_ON_LINUX_CI.md must match darwinkit@$dk_short ($DARWINKIT_RELEASE_TAG)"
grep -Fq "\`$DARWINKIT_APPIMAGE\`, SHA-256 \`$dk_sha_short\`" docs/APPLE_ON_LINUX_CI.md ||
    fail "docs/APPLE_ON_LINUX_CI.md must match $DARWINKIT_APPIMAGE SHA-256 $dk_sha_short"
grep -Fq "monorepo ($DARWINKIT_RELEASE_TAG, pinned by full commit SHA)" AGENTS.md ||
    fail "AGENTS.md must match darwinkit $DARWINKIT_RELEASE_TAG"

project=iosApp/iosApp.xcodeproj/project.pbxproj
targets=$(awk '/Begin PBXNativeTarget section/ { targets = 1; next }
               /End PBXNativeTarget section/ { targets = 0 }
               targets && /^[[:space:]]*name = / { print tolower($0) }' "$project")
[[ -n $targets ]] || fail "no native target names found in $project"

matrix=docs/PLATFORM_CAPABILITIES_AND_LIMITATIONS.md
check_apple_target() {
    local integration=$1 target_pattern=$2 status
    status=$(awk -F '\\|' -v integration="$integration" '$2 == " " integration " " {
        gsub(/^[[:space:]]+|[[:space:]]+$/, "", $3)
        print $3
    }' "$matrix")
    case $status in
        Staged) ;;
        Embedded)
            [[ $targets =~ $target_pattern ]] || fail "$matrix marks $integration Embedded, but its native target is absent from $project"
            ;;
        *) fail "$matrix must give $integration one status, Staged or Embedded" ;;
    esac
}

check_apple_target "iOS Credential Provider" 'credential[[:space:]_-]*provider'
check_apple_target "iOS Widget" 'widget'
check_apple_target "Safari XPC" 'safari.*(xpc|broker)|(xpc|broker).*safari'

printf 'Documentation parity passed.\n'
