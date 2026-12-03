## CLI access to an enrolled desktop Local API

Start and unlock the desktop broker and enable the Secure Local API. Register the CLI's Ed25519 public key for one client ID, vault ID and the allowed opaque item IDs. Configure the CLI process with the matching settings.

| Environment variable | Value |
| --- | --- |
| PASSVAULT_CLI_ENABLED | Exactly `1` to activate |
| PASSVAULT_CLI_PORT | Port reported by the broker |
| PASSVAULT_CLI_HOST | Optional literal `127.0.0.1` (default) or `::1` |
| PASSVAULT_CLI_BROKER | Broker identifier |
| PASSVAULT_CLI_CLIENT | Registered client identifier |
| PASSVAULT_CLI_VAULT | Registered vault identifier |
| PASSVAULT_CLI_KEY | Path to an owner-protected binary PKCS#8 Ed25519 private key |
| PASSVAULT_CLI_CERT | Path to the trusted broker certificate in X.509 PEM or DER format |

Provision the certificate and key paths through a trusted local channel. The certificate must cover the configured loopback IP. Run `passvault status` to check enrollment and `passvault list` to list scoped item IDs. Reading a password or API token requires a matching enrolled read-field operation and broker approval. Other CLI protocols require capabilities beyond the Local API.
