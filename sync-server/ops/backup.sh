#!/usr/bin/env bash
# Run as the storage owner from cron, with a private writable backup directory.
set -euo pipefail
umask 077
: "${PASSVAULT_SYNC_DATA_DIR:?}" "${BACKUP_DIR:?}"
root=$(cd "$(dirname "$0")/.." && pwd)
archive="$BACKUP_DIR/passvault-$(date -u +%Y%m%dT%H%M%SZ).tar.gz"
node "$root/src/cli.js" backup:create --data-dir "$PASSVAULT_SYNC_DATA_DIR" --out "$archive"
echo "$archive"
