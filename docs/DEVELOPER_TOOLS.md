# Desktop developer tools

The CLI launchers are `passvault`, `passvault-cli` and `passvault-mcp`. `passvault` and `passvault-cli` run the CLI application while `passvault-mcp` (and `passvault mcp`) launches the headless MCP stdio server on Linux, macOS and Windows. Build a runnable directory with `:app-cli:installDist` or a ZIP with `:app-cli:distZip`. Each includes the POSIX launchers and Windows `.bat` counterparts under `bin/`, plus the application libraries. Run with a compatible Java runtime. The desktop GUI installers also bundle a native `passvault-mcp` launcher alongside PassVault. See [CLI installation and enrollment](../app-cli/README.md).

The distribution registers `LocalApiSessionProvider` through Java `ServiceLoader`. When enabled and configured, it authenticates to the unlocked desktop listener over loopback HTTPS. The desktop listener grants metadata access to enrolled item IDs. The provider can also send scoped operation requests to a broker that registers the corresponding profiles, supplies approval, and executes against the current vault session. Missing grants fail closed. See the [capability matrix](PLATFORM_CAPABILITIES_AND_LIMITATIONS.md) for desktop wiring and the [protocol reference](LOCAL_API_AND_MCP_SECURITY.md) for exact routes.

## Commands

| Command | Behavior |
|---|---|
| `status [--json]` | Reports whether the CLI has an authenticated broker session. A locked status is a successful status query. |
| `generate [--length N] [--passphrase] [--reveal]` | Generates locally. Output is redacted by default. Reveal requires a console and exact `yes` confirmation. |
| `list [--vault ID]` | Lists enrolled opaque item IDs from `/v1/metadata`. The parser accepts `--type`, which the bundled provider denies. |
| `get pv://VAULT/ITEM/FIELD [--field FIELD] [--reveal]` | Checks the matching field grant and returns `[redacted]` by default. `--field` allows a two-segment reference or overrides its third segment. Reveal requires a console, exact `yes` confirmation and broker approval. |
| `search QUERY` | Requests matching opaque IDs within the enrolled vault scope. |
| `totp pv://VAULT/ITEM[/totp]` | Requests the enrolled item's current code and prints it on stdout. |
| `expiration-check` | Requests opaque IDs for expiring items within the enrolled scope. |
| `git-credential get\|store\|erase` | Uses Git's stdin/stdout credential protocol with brokered destination and account bindings. |
| `ssh-agent --socket PATH` | Serves Unix SSH identity-list and signing requests through the scoped broker. |
| `run [--mask-secrets\|--allow-raw-secret-output] [--env NAME=pv://VAULT/ITEM/FIELD] [--env-file PATH] -- COMMAND [ARG...]` | Requests the approved invocation's field mapping and starts the child. Supply at least one mapping. |
| `mcp-serve` | Serves MCP over stdio using the broker's enrolled client, item and tool grants. |

`--json` works with status, generation, listing, redacted get, search and expiration checks. The JSON envelope has `version: 1` and `ok`, with either `data` or `error.code`. Reveal and protocol streams use their own output modes.

| Exit code | Meaning |
|---|---|
| `0` | Command succeeded, including a successful `status` reporting locked. |
| `2` | Invalid command or usage. |
| `3` | Historical locked-session code at the 2026-12-03 audit baseline `3c207d54`. |
| `4` | Locked or missing session, broker denial, or broker unavailability after enrollment. |
| `7` | Unexpected execution failure. |

`run` propagates the child's exit status after a successful launch, so its result can overlap the CLI codes.

## Runtime injection

The broker binds authorization to the resolved absolute executable, argument list, single-vault references and output mode. Mapping files contain references. The CLI rejects duplicate environment names and runtime or loader overrides, and starts the child with a cleared environment before applying the approved mapping. The child and its descendants can read those values. Output masking covers literal values on both stdout and stderr. Unmasked output requires `--allow-raw-secret-output` and a broker profile for that exact invocation. Keep plaintext out of command arguments and mapping files. Transformed output and files written by the child can expose secrets.

## SSH and Git clients

For SSH, put the socket in an owner-only directory and point the authorized client at it with `SSH_AUTH_SOCK`. The Unix transport checks directory ownership and permissions, sets the socket to 0600 and checks peer identity. `ssh-agent` requires an identity-list grant to start and the matching key grant for a signature. The bundled provider has a Unix socket adapter for macOS and Linux. Windows SSH agent operation requires a named-pipe adapter, which is pending.

For Git, configure a trusted repository to call the helper using the absolute launcher path. Git appends the operation name and passes an HTTPS destination over stdin. Enroll the exact action, normalized host, optional repository path and account. Use `credential.useHttpPath=true` when the binding includes a path. A successful `get` returns a credential to Git. Keep protocol streams out of traces and revoke the matching binding when retiring the client.

## MCP and auditing

MCP defaults to disabled and starts only with enrolled grants. `mcp-serve` supports `2024-11-05` and `2025-11-25`. Send `notifications/initialized` after negotiation before calling tools. Notifications omit the request ID and produce no response. The allowlist limits calls to opaque vault and item IDs and returns status or scoped metadata. The tools expose no plaintext field-read operation. Sensitive calls use the trusted broker approval path. Prompts, tool arguments and vault notes supply no authority.

`FileAuditTrail` is the durable redacted broker audit sink. It appends keyed chain entries containing time, event class, outcome and chain metadata. Broker integration must supply an owner-only file and a stable protected MAC key. See [Local API and MCP protocol](LOCAL_API_AND_MCP_SECURITY.md) for persistence and lifecycle details.
