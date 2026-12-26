# PassVault Cross-Platform Capabilities & OS Limitations Matrix

Reviewed 2026-12-03 for the independent-audit remediation tree. The table describes the host application entry points. See [Testing](TESTING.md) for the difference between source, fixture, installed UI and signed candidate evidence.

## 1. Platform capability matrix

| Capability | Android (API 24+) | iOS (18.5+) | macOS ARM64 / Intel (11+) | Windows (10/11) | Linux |
| --- | --- | --- | --- | --- | --- |
| Offline encrypted vault (Argon2id + XChaCha20-Poly1305) | Room schema v7 | Room schema v7 | Room schema v7 | Room schema v7 | Room schema v7 |
| Biometric hardware-bound VEK unlock | Strong biometric + Android Keystore AES-GCM (API 28+) | Face ID / Touch ID + Keychain `biometryCurrentSet` | Touch ID + Keychain `biometryCurrentSet` | Windows Hello + WebAuthn PRF and AES-GCM | Master password. See §2.1 for hardware keys. |
| Autofill and Quick Access | `AutofillService` (API 26+) and Credential Manager (API 34+) | Host app. See staged provider below. | Quick Access and Unix browser broker | Quick Access and named-pipe browser broker | Quick Access and Unix browser broker |
| Passkeys (WebAuthn / FIDO2) | Credential Manager Provider (API 34+) | Credential Provider staged | Core passkey storage and a capability-gated browser dispatcher. | Core passkey storage and a capability-gated browser dispatcher. | Core passkey storage and a capability-gated browser dispatcher. |
| Capture and app-switcher privacy | `FLAG_SECURE` and `setRecentsScreenshotEnabled(false)` where available | Opaque privacy cover on scene resign or lock | Focus-loss concealment and iconify | Focus-loss concealment and iconify | Focus-loss concealment and iconify |
| Clipboard protection | Ownership token, `EXTRA_IS_SENSITIVE` (API 33+) and deferred clear on focus return | `localOnly`, `expirationDate` and change count | Concealed/transient pasteboard markers and ownership clear | Clipboard History / Cloud Clipboard exclusion and ownership clear | Ownership-aware clear |
| Expiration and breach checks | Health UI and opt-in HTTPS breach lookup | Health UI and opt-in HTTPS breach lookup | Health UI and opt-in breach lookup | Health UI and opt-in breach lookup | Health UI and opt-in breach lookup |
| CLI and desktop Local API | Health UI for expiry | Health UI for expiry | JVM CLI and loopback HTTPS. Unix SSH transport. | JVM CLI and loopback HTTPS. SSH pipe pending. | JVM CLI and loopback HTTPS. Unix SSH transport. |
| Quick actions | Android widget and launcher actions | Widget and App Shortcuts staged | Quick Access | Quick Access | Quick Access |

The Android and iOS breach adapters query the HTTPS Pwned Passwords range endpoint on opt-in. The request sends a SHA-1 prefix, with the suffix matched locally. See [Migration and compatibility](MIGRATION_AND_COMPATIBILITY.md) for the Room v7 chain.

### Desktop developer tools and sync

- The CLI distribution registers `LocalApiSessionProvider` via `ServiceLoader`. The desktop Local API dialog enrolls selected item IDs for metadata access over loopback HTTPS. The provider implements field read, search, TOTP, expirations, Git, Unix SSH, environment resolution and MCP through the authenticated `/v1/ops/*` routes. Each operation requires a matching broker profile, trusted approval and a vault executor. See [Desktop developer tools](DEVELOPER_TOOLS.md) for command and packaging details and [Local API and MCP protocol](LOCAL_API_AND_MCP_SECURITY.md) for route and audit contracts.
- `:core:sync` contains encrypted sync, LAN pairing and transport code, plus adapters for self-hosted servers, WebDAV, Google Drive, Dropbox and a CloudKit bridge. Availability depends on a configured host adapter. The provider list in settings describes available integration choices when a host supplies them.
- The standalone `sync-server` authorizes ordinary head writes against the authenticated principal's device ID. Shared-head writes require a separate `write:shared-head` scope. `GET /healthz` checks liveness, and `GET /readyz` checks storage writability. The Docker image health check uses readiness. See [sync-server operation](../sync-server/README.md).
- P2pKit remains an evaluated optional adapter seam. The dependency is deferred pending a stable release, review and platform qualification. See the [P2pKit evaluation](P2PKIT_EVALUATION.md).

### Apple targets and production qualification

| Integration | Status | Delivery requirement |
| --- | --- | --- |
| iOS Credential Provider | Staged | Add the extension target and embed its signed product in PassVault. Register the App Groups and Keychain groups, and provision the host and extension bundle IDs. [Credential Provider packaging](IOS_CREDENTIAL_PROVIDER.md) |
| iOS Widget | Staged | Add and embed the WidgetKit extension with compatible bundle identities and provisioning. The fieldless widget design needs no shared vault App Group. [Widget packaging](MOBILE_WIDGETS_AND_SHORTCUTS.md) |
| Safari XPC | Staged | Add the signed Safari containing app and extension and register the App Group Mach service. Both sides need compatible profiles and entitlements. [Safari packaging](../browser-extension/safari/README.md) |

The checked-in iOS Xcode project defines the PassVault host app. Extension source, plist and entitlement files provide staging inputs. Apple physical hardware verification remains open for Keychain, Touch ID/Face ID, FIDO2 and protected-data lifecycle. All Apple CI, packaging, signing and store upload runs on `ubuntu-24.04` ([Apple on Linux CI](APPLE_ON_LINUX_CI.md)). The native UI matrix uses `ui-test-actions` v5.9.0 for Android, iOS (Simulator in `ios-linux/darwinkit` x86sim), Windows and Linux. macOS Desktop packages are cross-built with darwinkit packaging and verified structurally, not driven by UI automation. A passing installed/package UI run applies to the tested source and environment. Signed candidate verification, publisher-owned browser and app store identities, and production signing remain release gates. [#35](https://github.com/Apdelrahman1911/passvault/issues/35), [#132](https://github.com/Apdelrahman1911/passvault/issues/132), [#232](https://github.com/Apdelrahman1911/passvault/issues/232)

## 2. OS restrictions and companion packaging

### 2.1 Linux Biometric Key Wrapping
- **Restriction:** Standard Linux desktop distributions lack a uniform hardware-backed, biometric-gated key-unwrapping primitive equivalent to Android Keystore, Apple Secure Enclave Keychain (`biometryCurrentSet`), or Windows Hello WebAuthn PRF. `fprintd` / PAM returns only a boolean verification status rather than releasing a hardware-protected cryptographic key.
- **Alternative Investigated:** Storing an unwrapped or keyring-only VEK behind a boolean PAM prompt was rejected because it weakens cryptographic vault protection to a cosmetic UI gate.
- **Supported Behavior:** Linux uses master-password unlock and optional FIDO2/YubiKey hardware security keys (CTAP2 `hmac-secret` where supported by the authenticator).

### 2.2 Desktop System-Wide Screenshot Prevention
- **Restriction:** Linux (X11/Wayland) and macOS/Windows privileged capture tools do not allow portable, unprivileged user-space applications to reliably block all OS/compositor screen capture across display servers.
- **Supported Behavior:** PassVault does not claim unbreakable desktop screenshot blocking. Instead, Desktop conceals and iconifies the window on lock, enforces a 30-second external focus-loss lock budget, and masks all secrets by default until explicitly revealed.

### 2.3 Android Clipboard Access While Backgrounded (API 29+)
- **Restriction:** Since Android 10 (API 29), [Android ClipboardManager](https://developer.android.com/reference/android/content/ClipboardManager) restricts `getPrimaryClip()` / `getPrimaryClipDescription()` to the active focused app or default IME.
- **Supported Behavior:** PassVault sets `ClipDescription.EXTRA_IS_SENSITIVE` on API 33+ (triggering OS masking and system auto-clear) and retains its ownership token + pending clear duty when background reads return `null`, retrying immediately upon regaining window focus without overwriting newer unrelated clips.

### 2.4 Hardware-Bound Passkey Exportability
- **Restriction:** Per [W3C WebAuthn](https://www.w3.org/TR/webauthn/) and platform authenticator guarantees, hardware-bound passkeys created on FIDO2 security keys or Secure Enclave/StrongBox cannot export private key material.
- **Supported Behavior:** PassVault explicitly marks hardware-bound credentials as non-exportable and refuses to include their private material in plaintext exports, backups, or cross-device sync. Software-backed passkeys stored in PassVault are encrypted under VEK and sync/export only via authenticated E2EE channels.

### 2.5 Browser extensions and native messaging

- Chrome, Edge and Firefox use the encrypted desktop native messaging protocol. The launcher relays framed traffic to the desktop IPC endpoint. Its installer provides per-user registration and unregistration, including Windows registry entries. Ship the launcher with a protected installation path and trusted Node.js 22+ runtime. Use `installer/install.sh` on macOS/Linux or `installer/install.ps1` on Windows from the native messaging package. Select `--browser` and `--mode`. Use `--dry-run` to inspect the changes and `--uninstall` to remove the per-user registration. Set the matching extension IDs in `manifests/profiles.json` before packaging. Chrome and Edge production registration require assigned store IDs, and Firefox has a checked-in Gecko ID. [Browser package and protocol](../browser-extension/README.md), [native messaging installer](../app-desktop/native-messaging/README.md)
- On macOS and Linux the desktop broker binds a private Unix socket. On Windows the desktop broker binds a local user-scoped named pipe with an explicit DACL. Signed Windows browser runtime qualification remains open. Use a matching browser and native host profile when testing pairing, reconnect and uninstall.
- The native broker implements `copySecret` with a password-capable handle, native consent and session revalidation. The desktop host supplies its clipboard service so the broker copies locally and returns only a success flag and expiry. The extension enables Copy when the broker advertises support. The dispatcher handles browser passkey listing, creation and assertion for the primary unlocked vault when it advertises that capability. Signed browser and platform verification remains open.
- Safari uses its own containing app and native handler instead of the Chromium/Firefox stdio launcher. The staged handler needs a signed containing app and an App Group XPC broker service before browser pairing can run.
- The browser build produces unsigned Chrome, Edge, Firefox and Safari ZIPs. The Chrome smoke test uses a fixture broker. Publisher registration, signed end-to-end browser qualification and a native Safari runtime pass remain release gates.

### 2.6 Device Revocation & Previously Downloaded Data
- **Restriction:** In any end-to-end encrypted system, once an authorized device has legitimately decrypted a vault item, no cryptographic protocol can remotely erase copies already saved on that device.
- **Supported Behavior:** With the sync engine connected to a host, revoking a device rotates the vault sync root, publishes a signed membership update excluding the revoked device from all future epochs/updates, and clearly discloses to the user that previously synced secrets should be rotated if the device was lost or compromised.
