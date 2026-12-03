# Local API and MCP protocol

The two services require independent activation by a trusted desktop broker. Both default to disabled. The broker owns client enrollment, lifecycle events and the callbacks that approve and execute operations. The audit trail records the protocol, time and outcome in a keyed hash chain. Durable storage requires a broker-supplied append function and key.

## MCP over stdio

The broker supplies the authenticated client identity when it creates the service. Newline-delimited JSON-RPC requests are bounded to 64 KiB with at most eight nesting levels. Initialize the channel with `initialize`, discover granted names with `tools/list`, and invoke a tool with `tools/call`. The call parameters contain exactly `name` and `arguments`. Each tool accepts exactly two string arguments, `vault` and `item`.

| Granted tool | Successful text result |
|---|---|
| `list_redacted_metadata` | The single authorized opaque item ID |
| `run_with_secret`, `sign_ssh`, `generate_totp_or_password` | `completed` after broker approval and execution |

The allowlist checks the client, vault, item and operation together. Callers cannot supply shell commands, prompts or destinations. Each client sharing a policy instance has rolling budgets of 30 requests per minute, five sensitive operations per minute, ten distinct items per ten minutes and one pending approval. Approval expires after 60 seconds and the grant is checked again after approval. Reuse the same policy across channels to retain the budgets. Revoking it denies subsequent calls.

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
