# Operating PassVault Sync

Install Node 22+ and a dedicated passvault service identity. Install a root-owned release in /opt/releases, symlink /opt/passvault-sync-server to it, create /var/lib/passvault-sync owned by passvault (0700), and install the supplied service and socket units under /etc/systemd/system. Place these assignments in /etc/passvault-sync/env and export them in the admin shell as needed.

```sh
PASSVAULT_SYNC_HOST=127.0.0.1
PASSVAULT_SYNC_PORT=8787
PASSVAULT_SYNC_ALLOW_INSECURE_HTTP=true
PASSVAULT_SYNC_DATA_DIR=/var/lib/passvault-sync
PASSVAULT_SYNC_TOKENS_FILE=/etc/passvault-sync/auth/tokens.json
```

Create the private auth directory owned by passvault (0700). From the release directory run the CLI as passvault. Use a random opaque account namespace of 16–128 URL-safe characters and a unique device ID matching the head route for per-device publishing. Capture the single bearer output directly in the client's secret store.

```sh
node src/cli.js token:create --account ns_0123456789abcdef --device laptop_0123456789 --scopes read,write
node src/cli.js token:list
systemctl daemon-reload
systemctl enable --now passvault-sync.socket
node src/cli.js health:check --url http://127.0.0.1:8787
```

Use either the supplied Caddyfile (set SYNC_HOST and configure DNS for automatic certificate renewal) or nginx.conf (install a matching certificate and reload after renewal). Validate on the target with caddy validate or nginx -t. Match proxy body limits to backend limits. Expose only HTTPS externally. The Compose example uses its own direct TLS configuration on port 8443.

Devices publishing `passvault_shared_head_v1` need `--scopes read,write,write:shared-head`.
Grant the additional scope only to approved shared-head writers before upgrading.
New shared head writes store the authenticated writer alongside the ciphertext in
the same atomic file. An older server requires restoring a compatible snapshot
before serving a shared head written by this release.

The Compose service inherits the image's `/readyz` probe, which checks actual
writes on `/data`. Keep `/healthz` for process liveness. For a base image update,
verify the upstream `node:24-alpine` OCI index and target architectures, then
record the reviewed immutable index digest in the Dockerfile.

## Revocation and rotation

Provision a replacement label, switch the client, then run `node src/cli.js token:revoke --device laptop_0123456789`. File-backed ACL changes take effect at the next authentication. Leave PASSVAULT_SYNC_TOKENS_JSON unset. Concurrent admin writes fail while tokens.json.lock exists. After a killed CLI process, confirm no admin writer is running before removing the empty lock directory. TLS private keys belong to the proxy. Vault key rotation happens on clients.

## Backups and integrity

Run ops/backup.sh as passvault with BACKUP_DIR and PASSVAULT_SYNC_DATA_DIR exported (for example daily from cron). Use private off-host storage and separate protected backups of current ACLs and service configuration. Restoring older ACLs can reactivate revoked devices. Archive checksums detect damage; authenticate the archive separately before disaster recovery.

Online backup captures atomic heads first and immutable objects second. Each head is complete; use a filesystem snapshot or quiesce writes for a single instant across devices. Keep one writer process per data directory. Budget space for a complete archive and a separate restore. On a quiet filesystem run:

```sh
node src/cli.js storage:verify --data-dir /var/lib/passvault-sync
node src/cli.js backup:restore --archive /backups/example.tar.gz --data-dir /var/lib/passvault-restored
node src/cli.js storage:verify --data-dir /var/lib/passvault-restored
```

Restore stages on the destination filesystem and publishes only a verified tree into a fresh path. Rehearse with an isolated instance and compare head ETags. Stop both socket and service before switching production data directories. A verification error naming a .tmp file can indicate an interrupted write. Quiesce the service and inspect before removing it. Legacy opaque IDs without a .bin.sha256 record require a trusted original ciphertext digest from a client or prior verified backup; install that lowercase hex digest with no newline in the adjacent .bin.sha256 file (0600). SHA-256 object IDs verify directly.

## Upgrade and monitoring

Take and verify a backup, preserve the previous release and ensure releases use compatible storage formats. With passvault-sync.socket active, run `ops/upgrade.sh /opt/releases/passvault-sync-VERSION` as root using a trusted release. The socket stays open and queues new connections during graceful single-writer restarts; availability depends on backlog capacity and client timeouts. Failed restart or health checks switch the symlink back. For manual rollback run the same script with the previous compatible release. Incompatible migrations require a maintenance window and a verified pre-migration snapshot.

Monitor both health routes. Inspect JSON request events with `journalctl -u passvault-sync.service -o cat` and alert on repeated 5xx, 507, 429, latency, disk space and failed backup jobs. Request events contain status and elapsed milliseconds. Keep authorization headers, request bodies and token creation output out of logs.
