# P2pKit Security & Compatibility Evaluation

**Evaluated Library:** [`https://github.com/p2pKit/P2pKit`](https://github.com/p2pKit/P2pKit)
**Evaluated Version:** `v0.8.0-rc13` (Pre-release; no stable release published as of 2026-12-02)
**Decision:** **Defer direct binary production dependency; implement PassVault's own verified LAN P2P sync transport (`:core:sync`) using stable libraries and PassVault's audited libsodium cryptography, keeping an optional adapter seam for P2pKit once it ships an independently audited stable release.**

---

## 1. Compatibility Assessment

| Criterion | P2pKit `0.8.0-rc13` | PassVault Requirement | Verdict |
| --- | --- | --- | --- |
| Release stability | Pre-release (`0.8.0-rc13`, `latestRelease: null`) | **Strict stable-only dependency policy** (no alpha/beta/RC/snapshot) | **Blocker** |
| Platforms | Android API 24+, JVM 17, iOS 14+ (`iosArm64`, `iosSimulatorArm64`, `iosX64`) | Android 24+, iOS, macOS ARM64/Intel, Windows, Linux | Partial (Windows native RPC/provider qualification still incomplete per P2pKit `README.md` / `AUDIT_CHECKPOINT.md`) |
| Discovery & Transport | JmDNS (Android/JVM) + Bonjour (Apple) + TCP + `Noise_XX_25519_ChaChaPoly_SHA256` | Local LAN discovery, QR pairing, explicit approval, incremental E2EE sync | Protocol design is well-aligned |
| Dependency verification | Requires adding all P2pKit Maven modules + transitive JmDNS/crypto artifacts into `gradle/verification-metadata.xml` and `THIRD_PARTY_NOTICES.md` | Checksum-verified stable artifacts only | Deferred until stable |

## 2. Security Assessment

1. **Upstream Assurance Boundary**: P2pKit's own `SECURITY.md` explicitly states:
   > *"Independent secure-v2 interoperability validation and a professional cryptographic audit are still pending. The current release candidate must not be represented as independently audited or fully production validated."*
2. **Trust Boundary Separation**: Even when P2pKit reaches a stable audited release, P2pKit provides **transport & peer identity only** — it explicitly notes that application authorization, vault membership, device revocation, replay/rollback protection, and vault E2EE remain PassVault's sole responsibility.
3. **PassVault Independent LAN P2P Architecture**:
   - PassVault's `:core:sync` defines a clean `LanSyncTransport` interface (allowing a future stable P2pKit adapter without changing a single line of sync protocol code).
   - The shipped production LAN transport runs directly over local-network TCP + mDNS/Bonjour discovery with PassVault's own libsodium X25519 + XChaCha20-Poly1305 authenticated handshake, QR-code invitation binding, 6-word visual comparison code, explicit user approval on both devices, Ed25519 signed manifests, and independent vault E2EE sync roots.

## 3. Conditions for Future P2pKit Adoption

Before enabling a P2pKit transport adapter in production builds:
1. A stable (`>= 1.0.0` or non-RC) signed Maven Central release is published.
2. Independent cryptographic review of P2pKit's Noise XX implementation and framing is completed.
3. Physical-device interoperability passes across Android, iOS, macOS (ARM64 + Intel), Windows, and Linux.
4. All P2pKit transitive artifacts pass PassVault's SHA-256 `gradle/verification-metadata.xml` and OSV vulnerability checks.
