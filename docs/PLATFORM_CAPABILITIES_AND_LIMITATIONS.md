# PassVault Cross-Platform Capabilities & OS Limitations Matrix

PassVault targets **Android**, **iOS**, **macOS (ARM64 & Intel)**, **Windows**, **Linux**, and **Chrome, Microsoft Edge, Mozilla Firefox, and Safari** extensions. This document records both shipped capabilities and genuine operating-system restrictions — unsupported OS behaviors are never misrepresented as implemented or verified.

---

## 1. Platform Capability Matrix

| Capability | Android (API 24+) | iOS (18.5+) | macOS ARM64 / Intel (11+) | Windows (10/11) | Linux |
| --- | --- | --- | --- | --- | --- |
| Offline Encrypted Vault (Argon2id + XChaCha20-Poly1305) | Full | Full | Full | Full | Full |
| Biometric Hardware-Bound VEK Unlock | Strong Biometric + Android Keystore AES-GCM (API 28+) | Face ID / Touch ID + Keychain `biometryCurrentSet` | Touch ID + Keychain `biometryCurrentSet` | Windows Hello + WebAuthn PRF -> AES-GCM | Master password only (see §2.1) |
| Native AutoFill | `AutofillService` (API 26+) + Credential Manager (API 34+) | `ASCredentialProviderViewController` Extension | Quick Access + Browser Extensions (incl. Safari Web Ext) | Quick Access + Browser Extensions | Quick Access + Browser Extensions |
| Passkeys (WebAuthn / FIDO2) | Credential Manager Provider (API 34+) | Credential Provider Extension (`ASPasskeyCredentialIdentity`) | Core Passkey Store + Browser Extension Bridge | Core Passkey Store + Browser Extension Bridge | Core Passkey Store + Browser Extension Bridge |
| Screenshot / Capture Prevention | `FLAG_SECURE` + `setRecentsScreenshotEnabled(false)` | Opaque privacy cover on scene resign/lock | Focus-loss conceal/iconify (see §2.2) | Focus-loss conceal/iconify (see §2.2) | Focus-loss conceal/iconify (see §2.2) |
| Clipboard Protection | Ownership token + `EXTRA_IS_SENSITIVE` (API 33+) + focus-return deferred clear | `localOnly` + `expirationDate` + changeCount | Concealed/transient pasteboard markers + ownership clear | Clipboard History / Cloud Clipboard exclusion + ownership clear | Ownership-aware clear |
| Local P2P LAN Sync & Remote E2EE Sync | Full (mDNS/LAN + WebDAV, GDrive, Dropbox, Self-Hosted) | Full (Bonjour/LAN + WebDAV, GDrive, iCloud, Dropbox, Self-Hosted) | Full (Bonjour/LAN + WebDAV, GDrive, iCloud, Dropbox, Self-Hosted) | Full (mDNS/LAN + WebDAV, GDrive, Dropbox, Self-Hosted) | Full (mDNS/LAN + WebDAV, GDrive, Dropbox, Self-Hosted) |
| CLI, SSH Agent, Env Injection, Git Helper, MCP, Local API | Dev Vault & Expiration UI | Dev Vault & Expiration UI | Full (Unix socket / stdio / loopback) | Full (Named pipe DACL / stdio / loopback) | Full (Unix socket / stdio / loopback) |

---

## 2. Documented Genuine OS Restrictions & Alternatives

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

### 2.5 Safari Web Extension & Native Messaging on macOS / iOS
- **Restriction:** Apple Safari does not launch Chromium/Firefox stdio native messaging binaries (`com.passvault.native_messaging`). Safari Web Extensions must be packaged inside a signed macOS/iOS host application using `NSExtensionRequestHandling` (`SafariWebExtensionHandler`) and an Apple App Group.
- **Supported Behavior:** `browser-extension/safari/` provides the native `SafariWebExtensionHandler.swift` bridge communicating with the signed PassVault host app over an App Group / Keychain-protected local boundary, while Chrome, Edge, and Firefox use the authenticated encrypted stdio native messaging host.

### 2.6 Device Revocation & Previously Downloaded Data
- **Restriction:** In any end-to-end encrypted system, once an authorized device has legitimately decrypted a vault item, no cryptographic protocol can remotely erase copies already saved on that device.
- **Supported Behavior:** Revoking a device rotates the vault sync root, publishes a signed membership update excluding the revoked device from all future epochs/updates, and clearly discloses to the user that previously synced secrets should be rotated if the device was lost or compromised.
