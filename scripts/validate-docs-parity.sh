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
launcher_pair_pattern=$'^[a-zA-Z0-9_-]+\n[a-zA-Z0-9_-]+$'
[[ $launchers =~ $launcher_pair_pattern ]] || fail "expected two launcher names in app-cli/build.gradle.kts"
expected_launchers=$(printf '%s\n' "$launchers" | LC_ALL=C sort)

for doc in app-cli/README.md docs/DEVELOPER_TOOLS.md; do
    declared_launchers=$(awk -F '`' '/^The CLI launchers are `[^`]+` and `[^`]+`\./ { print $2; print $4 }' "$doc" | LC_ALL=C sort)
    [[ $declared_launchers == "$expected_launchers" ]] || fail "$doc must declare both Gradle launcher names"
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

documented_pin=$(sed -nE 's/^The native UI workflow pins `ui-test-actions` to `([^`]+)` \(`([^`]+)`\)\.$/\2 \1/p' docs/TESTING.md)
[[ $documented_pin == "$action_pin" ]] || fail "docs/TESTING.md must match the ui-test-actions SHA and version in $workflow"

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
