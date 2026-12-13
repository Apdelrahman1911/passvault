#!/usr/bin/env bash
# Run a command in its own cgroup v2 memory group that leaves RESERVE_GIB of RAM to the runner.
#
#   scripts/apple-linux/run-in-memory-cgroup.sh RESERVE_GIB COMMAND [ARG ...]
#
# A Kotlin/Native release link (compiler heap plus LLVM) can outgrow a hosted runner's RAM.
# Without a limit the kernel swaps whatever is coldest, including the runner agent, which then
# stops answering the service ("The hosted runner lost communication with the server").
# memory.max makes the kernel reclaim and swap the build's own pages first; swap stays allowed,
# so the build slows down instead of starving the runner. ubuntu-24.04 only (cgroup v2, sudo).
set -euo pipefail
[[ $# -ge 2 && $1 =~ ^[0-9]+$ ]] || { echo "usage: $0 RESERVE_GIB COMMAND [ARG ...]" >&2; exit 2; }
reserve_gib=$1
shift
cgroot=/sys/fs/cgroup
[[ -f $cgroot/cgroup.controllers ]] || { echo "cgroup v2 is required" >&2; exit 1; }
grep -qw memory "$cgroot/cgroup.controllers" || { echo "the cgroup v2 memory controller is unavailable" >&2; exit 1; }
total_kib=$(awk '$1 == "MemTotal:" { print $2 }' /proc/meminfo)
limit=$(( (total_kib - reserve_gib * 1024 * 1024) * 1024 ))
(( limit >= 4 * 1024 * 1024 * 1024 )) || { echo "RESERVE_GIB=$reserve_gib leaves less than 4 GiB for the command" >&2; exit 1; }
group="$cgroot/passvault-build-$$"
grep -qw memory "$cgroot/cgroup.subtree_control" || echo +memory | sudo tee "$cgroot/cgroup.subtree_control" >/dev/null
sudo mkdir "$group"
echo "$limit" | sudo tee "$group/memory.max" >/dev/null
echo "$$" | sudo tee "$group/cgroup.procs" >/dev/null
echo "memory cgroup: $group memory.max=$(( limit / 1024 / 1024 )) MiB (reserving ${reserve_gib} GiB of RAM)"
exec "$@"
