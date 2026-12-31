# PassVault CLI

The CLI launchers are `passvault`, `passvault-cli` and `passvault-mcp`. From the repository root, use `./gradlew :app-cli:installDist` for the runnable distribution in `app-cli/build/install/passvault/` or `./gradlew :app-cli:distZip` for a ZIP in `app-cli/build/distributions/`. Both packages include the three launchers under `bin/`, with `.bat` variants on Windows (`passvault-mcp` and `passvault mcp` launch the headless MCP stdio server using `PASSVAULT_MCP_TOKEN`). Set `JAVA_HOME` or put a compatible Java runtime (Java 17 or later) on the path. Provision this distribution separately from the desktop GUI installer.

## Commands

`status` reports the broker session state and `generate` works independently of the vault. The enrolled commands are `list`, `get`, `search`, `totp`, `expiration-check`, `git-credential`, `ssh-agent`, `run` and `mcp-serve`.

Start with `passvault status --json` and `passvault list`. Listing returns opaque enrolled item IDs. The bundled provider denies `list --type`. `get` reports redacted field access only if the broker advertises the field grant. `get --reveal` additionally requires an interactive console confirmation and broker approval. Search, TOTP, expirations, Git, SSH, environment resolution and MCP calls all require matching [scoped broker operations](../docs/LOCAL_API_AND_MCP_SECURITY.md#scoped-operations). The Unix SSH transport applies on macOS and Linux. See [Desktop developer tools](../docs/DEVELOPER_TOOLS.md#commands) for the full command syntax and [platform capabilities](../docs/PLATFORM_CAPABILITIES_AND_LIMITATIONS.md) for product wiring.

The exit codes are `0` for success (including `status` reporting locked), `2` for usage, `4` for locked, denied or unavailable broker access, and `7` for unexpected execution failure. The 2026-12-03 audit baseline used `3` for a missing broker session. `run` returns the child's exit status after launch.

## Enroll with the desktop Local API

The distribution registers `LocalApiSessionProvider` via Java `ServiceLoader`. Unlock PassVault Desktop and open Secure Local API. Supply the broker PKCS#12 keystore with a certificate for `127.0.0.1`, the CLI's public Ed25519 key as X.509 DER and up to 20 allowed opaque item IDs. The desktop dialog reports the assigned port, broker, client and vault IDs for the CLI settings.

| Environment variable | Value |
| --- | --- |
| `PASSVAULT_CLI_ENABLED` | Exactly `1` to activate |
| `PASSVAULT_CLI_PORT` | Port reported by the broker |
| `PASSVAULT_CLI_HOST` | Optional literal `127.0.0.1` (default) or `::1` if the broker is listening there |
| `PASSVAULT_CLI_BROKER` | Broker identifier |
| `PASSVAULT_CLI_CLIENT` | Registered client identifier |
| `PASSVAULT_CLI_VAULT` | Registered vault identifier |
| `PASSVAULT_CLI_KEY` | Path to an owner-protected binary PKCS#8 Ed25519 private key |
| `PASSVAULT_CLI_CERT` | Path to the trusted broker certificate in X.509 PEM or DER format |

Provision the certificate and key paths through a trusted local channel. The certificate must cover the configured loopback IP. When access ends, revoke the enrollment and disable the listener. Lock or session replacement revokes access. The MCP protocol versions, notifications and `FileAuditTrail` audit sink are documented in [Local API and MCP protocol](../docs/LOCAL_API_AND_MCP_SECURITY.md).
