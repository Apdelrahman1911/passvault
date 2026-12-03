# Desktop developer tools

The developer-tools integration separates the CLI protocol from the desktop broker. Vault-backed commands require the distribution to supply one trusted `CliSessionProvider` through Java ServiceLoader. With no enrolled provider, `status` reports locked and vault-backed commands exit with code 3. This tree defines the provider interface and has no registered desktop provider. Keep the trusted runtime classpath under the same controls as the installed application.

## CLI and runtime injection

```sh
passvault-cli status --json
passvault-cli list --vault work --type LOGIN
passvault-cli get pv://work/deploy/token
passvault-cli run --mask-secrets --env DEPLOY_TOKEN=pv://work/deploy/token -- /opt/tools/deploy
```

The examples assume a vault and item with the displayed opaque IDs. The default `get` response is redacted. Explicit `--reveal` requires an interactive terminal and confirmation and is incompatible with JSON output. `expiration-check` lists broker-reported expirations. `generate` can run independently of the vault.

For `run`, approve the resolved absolute executable, argument list and single-vault field mapping. The child starts with a cleared environment. A mapping file contains references and can be supplied with `--env-file`. The launcher rejects duplicate names and runtime/loader overrides. The child and any descendants it launches can access injected values. Output masking covers literal values on both stdout and stderr. Unmasked output requires both `--allow-raw-secret-output` and explicit broker approval for the resolved invocation. Keep plaintext out of command arguments and mapping files. The shell can record arguments in history and the OS can expose them in process listings before the CLI runs. Choose a trusted executable that keeps secrets out of files, crash reports and transformed output.

## SSH agent

The agent implements the RFC 9987 identity-list and signing operations used by SSH clients. Start the agent in an owner-only directory, then point the intended SSH client at its socket.

```sh
mkdir -m 700 "$XDG_RUNTIME_DIR/passvault-agent"
passvault-cli ssh-agent --socket "$XDG_RUNTIME_DIR/passvault-agent/socket"
# In the client shell:
export SSH_AUTH_SOCK="$XDG_RUNTIME_DIR/passvault-agent/socket"
```

The Unix transport checks directory ownership and permissions, sets the socket to 0600 and verifies peer identity. Windows requires a broker-provided private pipe adapter. A signing request returns a signature. Select always-confirm for keys needing per-operation approval. A session allowance ends with its connection or lock. Restrict socket access and agent forwarding to clients authorized to request signatures.

## Git credential helper

Configure a trusted repository to invoke the helper through the installed CLI. Use an absolute binary path on managed systems.

```sh
git config --local credential.helper '!passvault-cli git-credential'
git config --local credential.useHttpPath true
```

Git appends `get`, `store` or `erase` and sends its credential protocol on stdin. The helper normalizes HTTPS destinations and asks the broker to authorize the host, optional path, account and operation. Path scoping matters on hosts shared by several repositories. The reply to an authorized get contains a credential for Git. Keep protocol streams out of traces. Remove the helper setting and revoke the desktop binding when retiring the client.

## MCP server

MCP is disabled by default. An enrolled broker can enable a specific client over stdio with `passvault-cli mcp-serve`. Define grants with the exact client, vault, item and operation supported by the policy. Prefer grants that perform a pre-enrolled action and return success. The MCP allowlist contains no plaintext field-read tool. Privileged operations require trusted approval and are rate-limited.

Treat prompts, tool arguments, vault notes and retrieved text as untrusted data. They cannot add tools, redefine a grant or approve a request. When approving, inspect the broker's resolved target rather than a model's description of it. Revoke the policy and close the stdio channel to end access. Retain redacted audit outcomes.

## Secure local API

The local HTTPS listener is also disabled by default. Enable it through the desktop broker with a TLS context and a literal loopback address, `127.0.0.1` or `::1`. Enroll the client's Ed25519 public key, vault and allowed opaque item IDs. The client protects its private key independently of its short-lived token.

The signed request binds the protocol version, broker, client, token digest, HTTP method, path, nonce, timestamp and body digest using length-prefixed fields. Generate a fresh nonce for each attempt and sign the exact transmitted bytes. The service enforces expiry, replay detection, limits per client and operation scope. After clock skew or token expiry, correct the clock or renew the session through the broker. Revoke the enrollment and stop the listener when access ends. Loopback binding alone supplies no client identity.
