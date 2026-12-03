# PassVault V2 architecture

The integrated app uses Room schema v7 and reads v1/v2/v3 backup containers. The version catalog selects Kotlin 2.4.21, Compose Multiplatform 1.12.2 and `androidx.sqlite:sqlite-bundled:2.6.2`. Issue #241 pins the driver to retain the macOS Intel JNI library. Check the distribution's module list and installed platform targets before relying on a companion feature.

## From unlock to an item operation

1. The app verifies the database before mounting vault UI. The multi-vault catalog maps a selected vault identity to an app-private storage slot. Catalog updates encrypt the document and replace it atomically.
2. Each slot owns a Room database and a wrapped vault encryption key (VEK). Unlock derives a wrapping key from the password and vault-specific KDF parameters. The session manager checks the identity of the opened vault before admitting the database handle.
3. Reads and mutations take a vault-scoped session. The repository opens authenticated record envelopes inside that session. Cross-vault search takes explicit unlocked vault IDs, clears sensitive summaries and verifies session ownership again before returning results.
4. Lock revokes key access and starts UI cleanup. External navigation waits for an unlocked session and a resumed host. Browser clients and automation callers require separate authorization for the requested operation.

### Item model

| Wire ID | Type | Wire ID | Type |
|---|---|---|---|
| 1 | Login | 10 | Wi-Fi credential |
| 2 | Credit card | 11 | Database credential |
| 3 | Debit card | 12 | Server credential |
| 4 | Secure note | 13 | License key |
| 5 | Identity | 14 | Recovery codes |
| 6 | Passport | 15 | Bank account |
| 7 | Driver’s license | 16 | Encrypted file |
| 8 | SSH key | 17 | Certificate |
| 9 | API key | 18 | Custom template |

These IDs are part of the stored contract. Unknown IDs remain opaque and read-only. A v6 item can carry encrypted current state and revisions attached to a credential anchor. Templates have separate encrypted records. The Room schema, item type IDs and backup container evolve independently. See [migration and compatibility](MIGRATION_AND_COMPATIBILITY.md) for each upgrade from v1–v6 to v7.

## Component boundaries

| Component | Input and responsibility | Output or trust boundary |
|---|---|---|
| `:core:interchange` | Detect bounded external files, parse into an in-memory plan and preview duplicates and warnings | Apply the selected conflict policy in the authorized destination vault. Plans contain secrets. |
| `:core:passkeys` | Validate the relying party, origin and ceremony, and construct authenticator data and COSE public keys | Platform providers deliver registration results or signed assertions for the selected credential. |
| Browser extension | Capture the active origin and collect the user's selection | Browser native messaging crosses into the paired desktop host. Page text and frame contents are untrusted inputs. |
| Native messaging host | Restrict the browser manifest to approved extension IDs, validate bounded messages, and bind requests to origin and desktop authorization | Return the approved result to the extension. A caller-supplied extension ID is insufficient evidence of identity. |
| iOS Credential Provider | Accept the OS service identifier, verify an authorized session and match credentials | Deliver the selection through AuthenticationServices. WidgetKit uses a separate executable with separate entitlements. |
| `:core:devtools` and `:app-cli` | Adapt desktop broker operations to process, Git, SSH, MCP and local API protocols | Broker enrollment, approval and scope govern each operation. See the [operator guide](DEVELOPER_TOOLS.md). |
| `:core:sync` | Maintain membership, encrypt manifests and chunks, authenticate incoming state and resolve conflicts | The transport handles ciphertext and opaque identifiers. Authorized clients own decryption and merge decisions. |

## Self-hosted sync server

The client addresses a namespace under `/v1/n/`. It uploads immutable, content-addressed objects before publishing a device head. Initial head creation uses a conditional create. Updates supply the previously observed strong ETag. A precondition failure requires fetching the newer head and resolving divergence.

Deploy the matching server with namespace credentials, persistent object and head storage, and TLS for remote access. Check both `/healthz` and `/readyz`. Back up heads together with all referenced objects. Exercise restoration on an isolated server with an enrolled client before upgrading the live deployment. A bearer credential authorizes transport access. Clients still authenticate and decrypt the downloaded content.
The in-app self-hosted controls currently initialize a namespace for its first device. The app has no peer grant exchange or join flow. The local adapter synchronizes portable credential and item content. Folder and tag assignments, attachment data, encrypted files, and local history stay on the originating device.

Expansion state is scoped to the unlocked vault and encrypted with its vault key. Master key rotation starts a new expansion state epoch. Existing backup files retain their original backup passphrases. Recovery kit and emergency access controls are available on Desktop and Android. Desktop also reads expiry from stored X.509 certificates.
