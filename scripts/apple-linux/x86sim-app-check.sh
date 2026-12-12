#!/usr/bin/env bash
# Install, launch and keep PassVault running in x86sim; fail on exit or a crash report.
#
#   scripts/apple-linux/x86sim-app-check.sh DEVICE APP_BUNDLE BUNDLE_ID EVIDENCE_DIR
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
device=${1:?DEVICE}
app=${2:?APP}
bundle_id=${3:?BUNDLE_ID}
evidence=${4:?EVIDENCE_DIR}
mkdir -p "$evidence"
marker="$evidence/launch.marker"
x86sim --phone "$device" install "$app" > "$evidence/install.log" 2>&1
touch "$marker"
running() {
  x86sim --phone "$device" ps > "$evidence/ps.txt" 2>&1 || return 1
  grep -qE "(^|[[:space:]/])PassVault([[:space:]]|$)|$bundle_id" "$evidence/ps.txt"
}
for round in 1 2; do
  x86sim --phone "$device" launch "$bundle_id" > "$evidence/launch-$round.log" 2>&1
  # Kotlin/Native and Compose start through the x86sim JIT: give the first frame time.
  alive=0
  for _ in $(seq 1 45); do
    sleep 2
    if running; then alive=$((alive + 1)); else alive=0; fi
    (( alive >= 10 )) && break
  done
  x86sim --phone "$device" screenshot "$evidence/app-launch-$round.png" > /dev/null 2>&1 || true
  if (( alive < 10 )); then
    echo "PassVault did not stay running after launch $round" >&2
    x86sim --phone "$device" logs "$bundle_id" --lines 400 > "$evidence/os_log.txt" 2>&1 || true
    tail -n 80 "$evidence/os_log.txt" >&2 || true
    python3 -I "$root/scripts/apple-linux/x86sim-crashes.py" "$marker" "$bundle_id" PassVault "$evidence/crash-reports" || true
    exit 1
  fi
  [[ $round == 1 ]] && x86sim --phone "$device" terminate "$bundle_id" > /dev/null 2>&1 || true
  sleep 2
done
x86sim --phone "$device" logs "$bundle_id" --lines 400 > "$evidence/os_log.txt" 2>&1 || true
python3 -I "$root/scripts/apple-linux/x86sim-crashes.py" "$marker" "$bundle_id" PassVault "$evidence/crash-reports"
echo "app_boot bundle=$bundle_id launches=2 crash_reports=0"
