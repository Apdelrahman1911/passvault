#!/usr/bin/env bash
# Run Kotlin/Native iosSimulatorArm64 test executables inside a booted x86sim device.
#
#   scripts/apple-linux/x86sim-kexe-tests.sh DEVICE EVIDENCE_DIR MODULE_PATH...
#
# MODULE_PATH is a Gradle project directory (e.g. core/crypto); its
# build/bin/iosSimulatorArm64/debugTest/test.kexe must already be linked. Each run must
# report at least one executed test and no failures.
set -euo pipefail
device=${1:?DEVICE}
evidence=${2:?EVIDENCE_DIR}
shift 2
mkdir -p "$evidence"
status=0
for module in "$@"; do
  kexe="$module/build/bin/iosSimulatorArm64/debugTest/test.kexe"
  name=${module//\//-}
  test -f "$kexe" || { echo "missing $kexe" >&2; exit 1; }
  log="$evidence/kexe-$name.log"
  set +e
  x86sim --phone "$device" spawn --timeout 900 "$kexe" > "$log" 2>&1
  code=$?
  set -e
  passed=$(grep -Eo '\[  PASSED  \] [0-9]+ tests?' "$log" | grep -Eo '[0-9]+' | tail -n 1 || true)
  failed=$(grep -Ec '^\[  FAILED  \] [A-Za-z]' "$log" || true)
  echo "kexe module=$module exit=$code passed=${passed:-0} failed=$failed"
  if [[ $code != 0 || -z $passed || $passed == 0 || $failed != 0 ]]; then
    tail -n 60 "$log" >&2
    status=1
  fi
done
exit "$status"
