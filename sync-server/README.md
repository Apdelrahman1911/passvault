# PassVault Self-Hosted Zero-Knowledge Sync Server

PassVault's optional self-hosted synchronization server stores **only client-side end-to-end encrypted (E2EE) opaque objects and signed device head manifests**. It never receives master passwords, vault encryption keys (VEKs), sync roots, or plaintext vault items.

## Security Model & API Contract

- **Authentication**: Scoped bearer tokens stored on the server **exclusively as SHA-256 hex digests** (`tokens.json`), compared in constant time, with per-namespace ACLs (`read` / `write`), optional expiry, and instant revocation.
- **Transport**: TLS 1.3 required by default (`PASSVAULT_SYNC_TLS_CERT_PATH` / `PASSVAULT_SYNC_TLS_KEY_PATH`). Set `PASSVAULT_SYNC_ALLOW_INSECURE_HTTP=true` only when bound to `127.0.0.1` behind a TLS-terminating reverse proxy (Caddy / Nginx).
- **Immutable Objects**: `PUT /v1/n/{namespace}/objects/{id}` (create-only, verifies `X-Content-SHA256`, durable `fsync` + atomic rename, returns `409` on conflicting overwrite, `507` on quota exhaustion) and `GET /v1/n/{namespace}/objects/{id}`.
- **Compare-and-Swap Device Heads**: `GET /v1/n/{namespace}/heads` (paginated), `GET /v1/n/{namespace}/heads/{device}`, `PUT /v1/n/{namespace}/heads/{device}` requiring `If-None-Match: *` (create) or `If-Match: "<sha256>"` (update; returns `412 Precondition Failed` on conflict, `428` if missing).
- **Health Checks**: `GET /healthz` (liveness) and `GET /readyz` (storage writability readiness).

## Configuration

| Environment variable | Default | Applies to |
| --- | ---: | --- |
| `PASSVAULT_SYNC_MAX_OBJECTS_PER_NAMESPACE` | 10000 | Combined number of immutable objects and device heads in one namespace |
| `PASSVAULT_SYNC_MIN_OBJECT_CHARGE_BYTES` | 4096 | Minimum charge per stored file, including each digest sidecar, against the namespace byte quota |
| `PASSVAULT_SYNC_PRE_AUTH_RATE_LIMIT_PER_MIN` | 600 | Protected requests per socket peer IP per minute, before bearer verification |
| `PASSVAULT_SYNC_MAX_SOURCE_IPS` | 10000 | Source addresses tracked before least-recently-used eviction |

Clients behind the same reverse proxy share its source-address budget. The authenticated principal limiter also applies.

Generate a bearer token and compute its SHA-256 digest:

```bash
TOKEN="$(openssl rand -hex 32)"
SHA256="$(printf '%s' "$TOKEN" | sha256sum | awk '{print $1}')"
echo "Save this token in PassVault client only: $TOKEN"
echo "Put this SHA-256 digest in tokens.json: $SHA256"
```

Create `config/tokens.json` (mode `0600`):

```json
[
  {
    "id": "primary-laptop",
    "tokenSha256": "<64-char-lowercase-sha256>",
    "namespaces": ["ns_0123456789abcdef0123456789ab"],
    "scopes": ["read", "write"]
  }
]
```

## Deployment (Docker Compose)

```bash
docker compose up -d
curl -fsS https://127.0.0.1:8443/healthz
curl -fsS https://127.0.0.1:8443/readyz
```

## Administration and recovery

Use the [admin CLI](src/cli.js) with `npm run admin -- <command>`. The [operations runbook](ops/UPGRADE_AND_OPERATIONS.md) covers provisioning, live token changes, TLS, socket-activated upgrades, verification and recovery.
