# PassVault Desktop MCP Server

PassVault Desktop ships a production-grade, **headless** Model Context Protocol (MCP) stdio server (`passvault-mcp`) so AI coding and desktop assistants (Claude Code, Claude Desktop, Codex, Antigravity, Gemini Desktop, Cursor, and generic MCP clients) can securely use secrets and manage PassVault vaults without opening or unlocking the Desktop GUI.

## Security Model (`PVM1` Token-Wrapped Revocable Capability Slots)

1. **Zero idle VEK in RAM:** `passvault-mcp` holds only the user-provided bearer token (`PASSVAULT_MCP_TOKEN`) in a wipeable `CharArray`. On every tool call, it re-reads the `mcp_token_slots` row in SQLite, verifies the HKDF-derived verifier in constant time, checks expiration/lockout/scope/vault-generation, unwraps an ephemeral Vault Encryption Key (VEK), executes the single tool call, and immediately zeroizes the VEK in `finally`.
2. **Revocable & Generation-Bound:** Revoking a token in PassVault Desktop deletes its SQLite capability slot so the very next call from an already-running `passvault-mcp` process fails with JSON-RPC `-32001`. Master-password/VEK rotation (`rotateMasterKeyAndPassword`), compromise rotation, and backup restore atomically clear all `mcp_token_slots` rows and bump the vault generation.
3. **Flexible Lifetimes:** Users can choose `15 minutes`, `1 hour`, `24 hours`, `7 days`, `30 days`, or `Never expires`. Both `expires_at` (encoded as `0L` in AAD when null) and the canonical JSON scope policy are authenticated in the wrapped VEK's XChaCha20-Poly1305 AEAD associated data (AAD), preventing offline SQLite tampering.
4. **Brute-Force Lockout & Environment-Only Secret Transport:** Repeated invalid token attempts trigger progressive backoff (starting at attempt 3) and permanent token lockout after 20 failures (`MAX_FAILED_ATTEMPTS_BEFORE_LOCK = 20`). `passvault-mcp` accepts tokens **exclusively** via the `PASSVAULT_MCP_TOKEN` environment variable and exits with status `2` if `--token` or positional arguments are passed.
5. **Multi-Process SQLite Safety:** Desktop GUI and headless `passvault-mcp` share `vault.db` concurrently via SQLite WAL mode, `PRAGMA busy_timeout = 10000`, `PRAGMA synchronous = NORMAL`, advisory `FileChannel.lock()` locks for attachments/catalog, and live `WatchService` + `PRAGMA data_version` UI auto-refresh.

## Desktop Setup (`AI & MCP Access`)

1. Open **PassVault Desktop** -> **Settings** -> **AI & MCP Access** (also accessible from **Developer Tools**).
2. Under **Create MCP token**:
   - Enter a descriptive **Token name** (e.g. `Claude Code`).
   - Choose **Expiration** (`15m`, `1h`, `24h`, `7d`, `30d`, or `Never expires`).
   - Choose **Permissions**:
     - **Blind Use Only (recommended):** metadata, TOTP, `attachment_list`, blind-safe `attachment_download`, `secret_run_command`, `secret_render_file`, `secret_http_request`, generator, health audit (cannot read plaintext secrets or receive file bytes in JSON-RPC).
     - **Read & Use:** adds `item_get`.
     - **Read, Create & Edit:** adds create, update, trash/restore, folders, and tags.
     - **Full Control:** adds permanent delete and empty trash.
   - Optionally restrict **Folder scope** to a single folder.
   - Confirm with your **Master password**.
3. Copy the one-time `pvm1_...` token from the reveal dialog (shown once) and copy the ready-to-paste snippet from **Client setup**.

## Headless Terminal Setup (`passvault-cli`, No GUI Required)

On headless Linux servers and VPS hosts where no X11/Wayland display is attached, you can initialize a vault and manage MCP capability tokens directly over SSH via `passvault-cli`:

```bash
# 1. Initialize a new vault (prompts with echo disabled on a TTY; never accepts --password)
passvault-cli vault init

# 2. Issue an MCP token and write it atomically into a 0600 env file (never printed on screen)
passvault-cli mcp token create \
  --name "Mac SSH Bridge" \
  --ttl never \
  --preset blind-use \
  --output-env-file /root/.config/passvault/mac-mcp.env

# 3. Inspect active tokens (metadata only; never reveals bearer secrets)
passvault-cli mcp token list --json

# 4. Revoke one token or all tokens immediately
passvault-cli mcp token revoke --id <token-id>
passvault-cli mcp token revoke --all
```

- **Supported flags on `mcp token create`:** `--name <label>`, `--ttl 15m|1h|24h|7d|30d|never` (default `24h`), `--preset blind-use|read-use|read-write|full-control` (default `blind-use`), optional `--vault <handle>` and `--folder <folderId>`, `--output-env-file <path>` (`0600` atomic write, rejects symlinks and vault-dir paths), `--overwrite`, `--password-stdin` (for non-interactive automation), and `--json`.
- **Forbidden CLI flags:** `--password`, `-p`, `--token`, and `-t` are strictly rejected (`exit 2`).

### Remote Mac-to-VPS SSH Stdio Bridge

To let a local MCP client (e.g. on macOS) talk directly to a vault hosted on a Linux VPS without exposing any network port or placing the raw token in CLI arguments:

```bash
# On the VPS: /usr/local/bin/passvault-mcp-ssh (chmod 755)
#!/usr/bin/env bash
set -euo pipefail
set -a
source /root/.config/passvault/mac-mcp.env   # chmod 600
set +a
exec /opt/passvault/bin/passvault-mcp
```

```json
{
  "mcpServers": {
    "passvault-vps": {
      "command": "ssh",
      "args": [
        "-T",
        "-o", "BatchMode=yes",
        "-o", "ServerAliveInterval=30",
        "root@<your-vps-host>",
        "/usr/local/bin/passvault-mcp-ssh"
      ]
    }
  }
}
```

*(Note: filesystem-path tools such as `attachment_upload`, `attachment_download`, `secret_render_file`, and `secret_run_command` execute on the remote VPS host.)*

## Installed `passvault-mcp` Binary Paths

The native `passvault-mcp` launcher is bundled inside every PassVault Desktop installation and also shipped in the standalone `passvault-cli-<version>.{tar.gz,zip}` archives:

- **Linux (`.deb` / `.rpm`):** `/opt/passvault/bin/passvault-mcp`
- **Windows (`.msi` / `.exe`, console subsystem):** `C:\Program Files\PassVault\passvault-mcp.exe`
- **macOS (`.dmg` / `.app`):** `/Applications/PassVault.app/Contents/MacOS/passvault-mcp`

## Example Client Configuration

### Claude Code / Claude Desktop / Cursor / Antigravity / Gemini Desktop (JSON)

```json
{
  "mcpServers": {
    "passvault": {
      "command": "/opt/passvault/bin/passvault-mcp",
      "args": [],
      "env": {
        "PASSVAULT_MCP_TOKEN": "<paste-your-passvault-mcp-token>"
      }
    }
  }
}
```

### Codex (`~/.codex/config.toml`)

```toml
[mcp_servers.passvault]
command = "/opt/passvault/bin/passvault-mcp"
args = []

[mcp_servers.passvault.env]
PASSVAULT_MCP_TOKEN = "<paste-your-passvault-mcp-token>"
```

## Protocol, Tools & Resources

- **Transport & Protocol:** Line-delimited JSON-RPC 2.0 over stdio (`2025-11-25` and `2024-11-05`), bounded to 2 MiB frames and JSON depth 64.
- **Read-Only Resources (3):** `passvault://vault/status`, `passvault://vault/summary`, `passvault://vault/health`.
- **Typed Tools (32):**
  - **Vault:** `vault_info`, `vault_list`
  - **Items (all 18 `VaultItemType`s):** `item_list`, `item_search`, `item_get_metadata`, `item_get`, `item_create`, `item_update`, `item_trash`, `item_restore`, `item_delete_permanent`, `item_revisions`, `item_restore_revision`, `item_duplicate`
  - **TOTP:** `totp_generate`
  - **Path-Only Encrypted Binary Attachments (zero Base64 in JSON-RPC):**
    - `attachment_list` (`READ_METADATA`): lists attachment metadata (`attachmentId`, `fileName`, `mimeType`, `sizeBytes`, `createdAt`, `availability`) with zero file bytes.
    - `attachment_upload` (`CREATE` or `UPDATE`): streams a local regular file from `sourcePath` directly into PassVault's encrypted `AttachmentBlobStore` under `.attachments.lock` (rejects `base64Content`, symlinks, directories, FIFOs/devices, traversal segments, vault-directory paths, and `AttachmentPolicy` size/count overflows); returns metadata + SHA-256 only.
    - `attachment_download` (`USE_SECRETS` or `READ_SECRETS`, blind-safe): streams an encrypted attachment directly to `outputPath` via a same-directory temp file created atomically with `0600` POSIX permissions (or current-user-only Windows ACL) before atomic move, rejecting `returnBase64`, symlinks, traversal segments, vault-directory destinations, and existing targets unless `overwrite: true`; returns `{outputPath, fileName, bytesWritten, sha256}` only. *(On macOS, pass real non-symlinked paths such as `/Users/...` or `/private/tmp/...`.)*
    - `attachment_delete` (`UPDATE` or `PERMANENT_DELETE`, requires `confirm: true`): deletes the attachment record and removes its encrypted blob under `.attachments.lock`.
  - **Safe Secret Usage:**
    - `secret_run_command`: injects `pv://<itemId>/<field>` into child env vars via `RuntimeEnvironment`, enforces absolute executable path, scrubs raw/Base64/Base64URL/URL-encoded secrets from output.
    - `secret_render_file`: renders `{{pv://<itemId>/<field>}}` atomically into an owner-only `0600` file (rejects symlinks).
    - `secret_http_request`: JDK `HttpClient`, `https://` only, resolves and blocks loopback/private/link-local/CGNAT/cloud-metadata/IPv6-ULA/IPv4-mapped addresses on every redirect hop, enforces size/timeout caps, and scrubs secrets from returned headers and body.
  - **Organization:** `folder_list`, `folder_save`, `folder_delete`, `tag_list`, `tag_save`, `tag_delete`
  - **Trash, Generator & Health:** `trash_list`, `trash_empty`, `generate_secret` (`password`, `passphrase`, `username`), `health_audit`

## Redacted Audit Log

Every MCP action appends an HMAC-SHA256 hash-chained redacted JSONL record (`timestamp`, `tokenId`, `tool`, `vaultHandle`, `itemId`, `outcome`) to `~/.passvault/mcp/mcp-audit.jsonl` (owner-only `0600`). Raw bearer tokens and plaintext secret values are never logged.
