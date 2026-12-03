#!/usr/bin/env bash
# root: upgrade.sh /opt/releases/passvault-sync-VERSION
set -euo pipefail
root=/opt/passvault-sync-server
candidate=$(realpath "${1:?provide an installed release directory}")
[[ -L "$root" && -f "$candidate/src/index.js" ]]
exec 9>/run/lock/passvault-sync-upgrade.lock
flock -n 9
previous=$(readlink -f "$root")
systemctl is-active --quiet passvault-sync.socket
(cd "$candidate" && npm test)
stage=$(mktemp -d /opt/.pv-upgrade.XXXXXX)
trap 'rm -rf "$stage"' EXIT
switch_release() {
    ln -s "$1" "$stage/current"
    mv -Tf "$stage/current" "$root"
}
healthy() {
    node "$root/src/cli.js" health:check --url http://127.0.0.1:8787
}
rollback() {
    trap - ERR INT TERM
    switch_release "$previous"
    systemctl restart passvault-sync.service
    healthy
    exit 1
}
switch_release "$candidate"
trap rollback ERR INT TERM
systemctl restart passvault-sync.service
healthy
trap - ERR INT TERM
