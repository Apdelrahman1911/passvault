# Local API and MCP protocol

The Local HTTPS API defaults to disabled. The CLI distribution registers `LocalApiSessionProvider` via Java `ServiceLoader` to authenticate to it. The broker owns enrollment, lifecycle and approval. The CLI starts MCP on stdio only if the authenticated broker advertises MCP grants. Scoped operation routes require enrolled profiles and a trusted executor. See [platform capabilities](PLATFORM_CAPABILITIES_AND_LIMITATIONS.md) for the desktop entry point.

## MCP over stdio

The broker supplies the authenticated client identity when it creates the service. Newline-delimited JSON-RPC requests are bounded to 64 KiB with at most eight nesting levels. Send `initialize` with `params.protocolVersion`. The server echoes a supported offer (`2024-11-05` or `2025-11-25`) and otherwise responds with `2025-11-25`. Follow with `notifications/initialized` before `tools/list` or `tools/call`. JSON-RPC notifications omit `id` and receive no response. Other well-formed notifications are ignored, with no tool execution. `ping` accepts a request before initialization. The call parameters contain exactly `name` and `arguments`. Each tool accepts exactly two string arguments, `vault` and `item`.

| Granted tool | Successful text result |
|---|---|
| `list_redacted_metadata` | The single authorized opaque item ID |
| `run_with_secret`, `sign_ssh`, `generate_totp_or_password` | `completed` after broker approval and execution |

The allowlist checks the client, vault, item and operation together. The CLI forwards each granted call to the broker's `/v1/ops/mcp/call` route. The stdio service never exposes a field-read tool. Callers cannot supply shell commands, prompts or destinations. Each client sharing a policy instance has rolling budgets of 30 requests per minute, five sensitive operations per minute, ten distinct items per ten minutes and one pending approval. Approval expires after 60 seconds and the grant is checked again after approval. Reuse the same policy across channels to retain the budgets. Revoking it denies subsequent calls.

## Local HTTPS API

The broker supplies a TLS context and selects literal loopback address `127.0.0.1` or `::1`. The listener chooses a port. The client must authenticate the broker certificate. The service checks the loopback peer and Host header and rejects query strings, browser Origin, cookies, forwarding and content-encoding headers. POST requests require JSON and bodies are limited to 64 KiB. Responses specify `Cache-Control: no-store`.

1. Register an Ed25519 public key, client ID, vault ID and up to 20 opaque item IDs with the broker.
2. POST `{"clientId":"…"}` to `/v1/challenges`. The response includes `challengeId`, `nonce` and `expiresAt`. Challenges expire after 30 seconds and issuance is limited to ten per minute per listener.
3. POST `clientId`, `challengeId` and a base64url Ed25519 `signature` to `/v1/sessions`. Sign the ordered strings `pv-session-v1`, challenge ID, nonce, client ID, broker ID and `pv-api-v1`. Each string is UTF-8 with a four-byte big-endian byte-length prefix. Successful enrollment returns a five-minute bearer token and expiry. Each challenge can be used once.
4. Send the token in `Authorization: Bearer <token>`. Include `X-PV-Nonce` (32 lowercase hex digits), `X-PV-Time` (epoch seconds within 30 seconds of broker time) and `X-PV-Proof` (base64url Ed25519 signature). Use the same length-prefix encoding for `pv-api-v1`, broker ID, client ID, lowercase hex SHA-256 of the token, HTTP method, raw path, nonce, timestamp and lowercase hex SHA-256 of the exact body bytes. The broker consumes each accepted nonce within the proof validity window. A per-client bucket holds 30 requests and refills at one every two seconds.

| Route | Request | Response |
|---|---|---|
| POST /v1/metadata | `vaultId` | Enrolled item IDs in `items` |
| POST /v1/operations | `vaultId`, `operation`, `itemId`, `parameters` | 202 with `requestId` and `expiresAt` |
| POST /v1/results | `requestId` | 202 pending, 200 completed, or 403 denied |
| DELETE /v1/session | Empty body | 204 and session revocation |

Operations require a broker-enrolled profile matching the client and target and fresh approval. Parameters carry a UUID `operationId`. Only `read_field` accepts and requires `fieldId`, restricted to `password` or `api_token`. A successful read or signature can return a value. Other operations return status only. Results are session-bound, single-use and available for at most 30 seconds after completion. The broker's lock method clears enrollments, sessions and pending operations and stops the listener.

Errors return `{"code":"denied"}`. HTTP status distinguishes malformed input (400), invalid or replayed proofs (401), denied scope or operation (403), missing route/result (404), reused operation ID (409), oversized body (413), rate limit (429) and locked service (503).

## Scoped operations

All routes below use POST and the authenticated proof described above. Discover scope with a body containing only `vaultId` at `/v1/ops/capabilities`. It returns enrolled route suffixes in `operations`, authorized item/field bindings in `fields` and item/tool bindings in `mcp`.

Submit an operation with `vaultId`, a fresh UUID `operationId`, and an `arguments` object. The broker matches the client and vault, checks item membership where applicable and requires an exact enrolled operation binding. The approval callback receives the resolved input. A successful submission returns 202 with `requestId` and `expiresAt`. Poll `/v1/results` using that request ID and the same session. A completed scoped result has `status: "completed"` and a `value` string containing a JSON object. The pending, denied and single-use result rules also apply to scoped requests.

| POST route | Arguments and scope | Completed result |
|---|---|---|
| `/v1/ops/field` | Enrolled `item` and `field` | `value` |
| `/v1/ops/totp` | Enrolled `item` | Code in `value` |
| `/v1/ops/search` | `query` scoped to allowed items | `items` |
| `/v1/ops/expirations` | Empty object, scoped to allowed items | Expiring item IDs in `items` |
| `/v1/ops/git` | `action` (`get`, `store`, or `erase`), canonical HTTPS `host`, optional `path` (null when absent), and `username`. Only `store` includes `password`. For `get` and `erase`, a null username requires a unique matching enrolled account. | `username` and `password` for `get`, empty object for `store` and `erase` |
| `/v1/ops/ssh/list` | Empty object | `keys` containing public key blobs and comments |
| `/v1/ops/ssh/sign` | Enrolled public `key` blob and `challenge`, both base64 | Base64 `signature` |
| `/v1/ops/env/resolve` | Exact `command` array (absolute executable followed by arguments), `references` mapping names to scoped `pv://` fields, and `rawOutput` Boolean | Values keyed by the requested environment names |
| `/v1/ops/mcp/call` | Enrolled `item` and allowlisted `tool` | Empty object on success. The stdio service formats the public result. |

The `/v1/operations` route above uses the earlier operation names and request shape. The bundled provider uses the scoped routes.

## Audit storage and access lifecycle

`AuditTrail` records redacted event classes and outcomes in a keyed hash chain. `FileAuditTrail` persists those records as JSON Lines with index, time, event class, outcome and digest. It checks file ownership and permissions, restores and verifies the existing chain on open, and forces each append to disk. Use one instance per private file and reuse the same protected MAC key across restarts. Request arguments, vault contents, credentials and tool results stay out of the trail. The default `AuditTrail` is in memory. The desktop listener and CLI stdio process currently use this default. A broker deployment must explicitly attach `FileAuditTrail` to retain records across restarts.

Lock, session replacement or listener shutdown closes enrolled access through the desktop host. Revoking a client drops its sessions, profiles and pending operations. Results belong to the authenticated session that submitted the request, including when two sessions use the same enrollment.
