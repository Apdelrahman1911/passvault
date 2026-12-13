#!/usr/bin/env bash
# Run a Gradle command, retrying only when plugin/dependency resolution is refused.
#
#   scripts/gradle-resolution-retry.sh ./gradlew TASK ... [OPTIONS]
#
# CI Gradle homes start cold, and a hosted runner is sometimes refused by the plugin and
# dependency repositories for minutes ("Plugin ... was not found in any of the following
# sources"). Other failures exit at once. Each refusal logs the HTTP status of the reviewed
# repositories; after the last attempt a --info rerun prints only the resolution cause lines.
set -euo pipefail
[[ $# -ge 1 ]] || { echo "usage: $0 GRADLEW [ARG ...]" >&2; exit 2; }
log=$(mktemp "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/gradle-resolution.XXXXXX")
trap 'rm -f "$log"' EXIT
pattern='was not found in any of the following sources|Could not resolve all|Could not GET|Received status code (403|429|5[0-9][0-9])'
probe() {
  local url
  for url in \
    https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/multiplatform/org.jetbrains.kotlin.multiplatform.gradle.plugin/maven-metadata.xml \
    https://plugins.gradle.org/m2/org/gradle/toolchains/foojay-resolver-convention/org.gradle.toolchains.foojay-resolver-convention.gradle.plugin/maven-metadata.xml; do
    curl -sS -o /dev/null --max-time 20 -w "repository probe: %{http_code} via %{remote_ip} ${url%%/org/*}\n" "$url" || true
  done
}
for attempt in 1 2 3; do
  if "$@" 2>&1 | tee "$log"; then
    exit 0
  fi
  grep -Eq "$pattern" "$log" || exit 1
  echo "::warning::Gradle repository resolution was refused (attempt $attempt of 3)"
  probe
  if (( attempt < 3 )); then sleep $(( attempt * 60 )); fi
done
"$@" --info 2>&1 | grep -E 'Could not|status code|refused|unreachable|timed out|Exception: |SSL|handshake|resolve plugin' | head -40 || true
exit 1
