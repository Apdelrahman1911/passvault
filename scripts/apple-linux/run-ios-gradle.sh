#!/usr/bin/env bash
# Run Gradle for one prepared Apple target on Linux and prove the requested tasks ran.
#
#   scripts/apple-linux/run-ios-gradle.sh TARGET [--require TASK]... [--allow-no-source TASK]... -- GRADLE_ARGS...
#
# Every --require task must appear in the plain console as executed, UP-TO-DATE or
# FROM-CACHE. SKIPPED fails, and so does any SKIPPED task for an Apple target: on Linux
# that is the signature of a disabled Kotlin/Native host. NO-SOURCE is accepted only for
# tasks listed with --allow-no-source.
set -euo pipefail

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
target=${1:?TARGET}
shift
required=()
allow_no_source=()
while [[ $# -gt 0 && $1 != -- ]]; do
  case "$1" in
    --require) required+=("$2"); shift 2 ;;
    --allow-no-source) allow_no_source+=("$2"); shift 2 ;;
    *) echo "Unknown option $1" >&2; exit 2 ;;
  esac
done
[[ ${1:-} == -- ]] && shift
: "${APPLE_LINUX_ROOT:?}"
# shellcheck disable=SC1090
source "$APPLE_LINUX_ROOT/env-$target.sh"
export PATH="$LLVM_HOME/bin:$PATH"
export KONAN_DATA_DIR=${KONAN_DATA_DIR:-$APPLE_LINUX_ROOT/konan}
# Seed the verified Konan host archives into this step's (possibly private) KONAN_DATA_DIR.
if [[ -n ${KONAN_DATA_DIR:-} ]]; then
  mkdir -p "$KONAN_DATA_DIR/dependencies/cache"
  cp -n -- "$KONAN_HOST_INPUTS/"*.tar.gz "$KONAN_DATA_DIR/dependencies/cache/"
fi
log_dir="$APPLE_LINUX_ROOT/logs"
mkdir -p "$log_dir"
log="$log_dir/gradle-$target-$(date +%s%N).log"
cd "$repo"
"$repo/scripts/apple-linux/trust-overlay-jars.sh" "$target"
set +e
"$repo/scripts/gradle-resolution-retry.sh" "$XTOOL_NATIVE_TOOL" gradle "$repo/gradlew" --console=plain "$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
set -e
if [[ $status != 0 ]]; then
  echo "Gradle failed for $target with exit $status" >&2
  exit "$status"
fi
python3 -I - "$log" "${#required[@]}" "${required[@]}" "${allow_no_source[@]}" <<'PY'
import re, sys
log, count = sys.argv[1], int(sys.argv[2])
required = sys.argv[3:3 + count]
allow_no_source = set(sys.argv[3 + count:])
outcomes = {}
for line in open(log, encoding="utf-8", errors="replace"):
    match = re.match(r"^> Task (\S+)(?: (UP-TO-DATE|SKIPPED|NO-SOURCE|FROM-CACHE|FAILED))?\s*$", line)
    if match:
        outcomes[match.group(1)] = match.group(2) or "EXECUTED"
errors = []
for task in required:
    outcome = outcomes.get(task)
    if outcome is None:
        errors.append(f"{task} did not run")
    elif outcome == "SKIPPED" or (outcome == "NO-SOURCE" and task not in allow_no_source):
        errors.append(f"{task} was {outcome}")
apple = re.compile(r"Ios(Arm64|SimulatorArm64|X64)|ios(Arm64|SimulatorArm64|X64)|Apple|Xcode", re.I)
for task, outcome in outcomes.items():
    if outcome == "SKIPPED" and apple.search(task) and task not in allow_no_source:
        errors.append(f"Apple task {task} was SKIPPED")
summary = {k: sum(1 for v in outcomes.values() if v == k) for k in sorted(set(outcomes.values()))}
print(f"gradle_task_outcomes={summary} required={len(required)}")
if errors:
    sys.exit("Task execution check failed:\n  " + "\n  ".join(errors))
PY
