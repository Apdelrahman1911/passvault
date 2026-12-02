# PassVault Secure Local API & Optional MCP Server Specification

> **Default state:** Both the **MCP Server** and the **Secure Local API** ship **DISABLED by default** on fresh installations and after backup restores. Enabling one never enables the other. Both are strictly local-only interfaces governed by the PassVault desktop broker and revoked immediately on vault lock.

---

## 1. Threat Model & Non-Negotiable Security Guarantees

- **Untrusted AI & Client Inputs:** Every MCP prompt, tool argument, item label, imported field, and HTTP request body is treated as untrusted input. Model text can never grant consent, widen scope, or construct shell commands.
- **No Unrestricted Vault Access:** Default-deny ACLs are keyed by `(clientId, vaultId, itemId, operation)` with optional field restrictions, destination constraints, absolute expiration, and use budgets. Wildcard future-item grants are prohibited.
- **Operation Execution Over Raw Secret Disclosure:** Prefer executing an authorized action on behalf of a client (e.g., signing an SSH challenge, running a pre-enrolled runtime profile with injected environment variables, or saving a newly generated password) rather than returning plaintext secret values.
- **Immediate Lock & Revocation Propagation:** Transitioning to `Locking` / `Locked`, system sleep, user logout, vault switch, or client revocation immediately revokes active capability tokens, cancels pending approval prompts, closes listeners/channels, and wipes transient buffers.
- **Tamper-Evident Redacted Audit Log:** Every registration, discovery, tool call, API request, denial, parser rejection, and error is logged with opaque IDs, timestamps, and outcomes — never secret values, request bodies, headers, proofs, search terms, or signatures.

---

## 2. Optional MCP Server (Local Stdio Only)

- **Transport:** Local stdio newline-delimited JSON-RPC 2.0 (`initialize`, `tools/list`, `tools/call`). Zero automatic discovery, zero open network ports.
- **Client Enrollment:** Client generates an Ed25519 signing key in OS-protected storage and registers its public key via PassVault's trusted UI with fingerprint confirmation.
- **Allowed Tools:**
  1. `list_redacted_metadata(vaultId, cursor?)` — returns at most 20 ACL-permitted opaque item IDs & types (labels require separate scope; zero secrets).
  2. `run_with_secret(operationId, parameters)` — runs one pre-enrolled fixed operation profile after human confirmation; returns broker status only (never raw child stdout/stderr).
  3. `sign_ssh(keyId, context, challenge)` — returns SSH signature only after trusted confirmation and destination/policy verification; private key never leaves broker.
  4. `generate_totp_or_password(targetId, destinationOperationId)` — delivers directly to an authorized sink or saves a newly generated password after confirmation; returns receipt only.
- **Anti-Bulk & Rate Limits:** Max 30 requests/min per client, 5 sensitive ops/min, 10 distinct items per 10 minutes, 1 outstanding approval prompt, 60-second single-use approval hash bound to canonical args/revision/session, and persistent rolling budgets across reconnects.

---

## 3. Optional Secure Local HTTP API (`v1`)

### Transport Binding
- Disabled by default. User explicitly selects a private owner-only Unix domain socket (`0600`), owner-only Windows Named Pipe (current logon SID DACL), or loopback-only `127.0.0.1` with TLS pinned during local enrollment.
- Rejects non-loopback peers, browser `Origin` headers, CORS, cookies, `X-Forwarded-*` headers, redirects, and compressed bodies. All responses set `Cache-Control: no-store`.

### Authentication & Replay Protection
1. **Challenge:** `POST /v1/challenges` `{ "clientId": "<uuid>" }` → `200` `{ "challengeId", "nonce" (32 random bytes), "expiresAt" (+30s) }` (single-use; max 10/min/profile).
2. **Session:** `POST /v1/sessions` `{ "clientId", "challengeId", "signature" }` (Ed25519 proof over domain `"pv-session-v1"`, challengeId, nonce, clientId, brokerId, audience) → `200` `{ "token", "expiresAt" (<= 5 min) }`.
3. **Per-Request Proof Headers:**
   - `Authorization: Bearer <token>`
   - `X-PV-Nonce: <128-bit random hex/base64url>` (atomically consumed per client for replay window)
   - `X-PV-Time: <unix epoch seconds>` (must be within ±30 seconds)
   - `X-PV-Proof: <base64url Ed25519 signature over length-prefixed ["pv-api-v1", brokerId, clientId, sha256(token), method, path, nonce, time, sha256(body)]>`

### Endpoints (`application/json`, max 64 KiB body, max depth 8, strict schema — unknown/duplicate keys rejected)

| Method & Route | Request Body | Response |
| --- | --- | --- |
| `POST /v1/metadata` | `{ "vaultId", "cursor"? }` | `200` `{ "items": [...], "nextCursor"? }` (redacted ACL-filtered page) |
| `POST /v1/operations` | `{ "vaultId", "operation", "itemId", "parameters" }` | `202` `{ "requestId", "expiresAt" }` (`read_field` requires explicit field ACL + fresh human approval; forbids SSH private keys, OTP seeds, master/session material) |
| `POST /v1/results` | `{ "requestId" }` | `202` pending or `200` single-use result (expires after 30s or lock) |
| `DELETE /v1/session` | `{}` | `204` immediately revokes current session token |

### Error Envelope & Status Codes
Errors return `{ "code": "<enum>", "requestId": "<uuid>" }` with standard HTTP statuses:
- `400` schema/validation error
- `401` invalid proof, expired/revoked session, or replayed nonce
- `403` scope/ACL denied
- `404` missing or inaccessible resource
- `409` revision or duplicate operation conflict
- `413` body > 64 KiB
- `429` rate/bulk budget exceeded
- `503` vault locked or API disabled
