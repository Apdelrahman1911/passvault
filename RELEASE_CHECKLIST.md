# PassVault release checklist

Do not publish an artifact while any required item is unchecked. Command evidence belongs in
[`docs/PRODUCTION_READINESS_AUDIT.md`](docs/PRODUCTION_READINESS_AUDIT.md).
Record the date, exact commit/tree, command, artifact identity and result for each candidate. The current Room schema is v7.

The 2026-09-03 audit recorded schema v1–v5 migration evidence. The 2026-12-03 source review confirmed the exports
through v7, including the v6 typed-item schema. Historical CI, package and simulator evidence is dated in the
[audit ledger](docs/PRODUCTION_READINESS_AUDIT.md#verification-command-log).
Candidate build `1017001` is already allocated and immutable (as of 2026-09-15). Promote only its recorded mobile
receipts. A changed-source candidate requires a separately authorized build number.

## Repository gates

- [ ] `./gradlew check` passes in this checkout with no ignored failure or static-analysis baseline.
- [ ] Desktop/JVM, Android host, and iOS simulator compilation/test tasks pass after the final source edit.
- [ ] `./gradlew :app-android:assembleRelease :app-android:bundleRelease` passes with R8/resource
  shrinking enabled.
- [ ] Android Debug is `PassVault Dev` / `com.passvault.android.debug`; Android Release remains `PassVault` /
  `com.passvault.android`. No testing-track flavor or F-Droid identity exists.
- [ ] The Xcode scheme runs Debug as `PassVault Dev` / `com.passvault.ios.debug` and archives Release as
  `PassVault` / `com.passvault.ios`.
- [ ] The release APK/AAB is signed with publisher-owned credentials and signature verification passes.
- [ ] The current-host Desktop package task and exact packaged-launch startup smoke pass after the final source edit.
- [ ] Desktop packages are built for every claimed OS and signed/notarized with publisher-owned credentials.
- [ ] Source scans found no vault export, signing file, strong secret signature, or sensitive production log; local
  configuration, signing material, `.pvault` files, and the local-only release runbook are ignored.
- [ ] Dependency checksum metadata is present and `verifyDependencies` passes.
- [ ] All reviewed Compose/presentation and Desktop native operational text is centralized in the shared resource
  catalog; resource keys are unique and presentation errors carry typed resource identifiers instead of
  pre-rendered English. Platform launcher metadata remains in its required native resource.
- [ ] Deprecated Gradle 10 source-set delegates and `kotlinx.datetime.Instant` aliases are removed; warning-mode
  configuration reports no Gradle deprecations.
- [ ] Every supported prior Room schema (1, 2, 3, 4, 5, and 6) upgrades non-destructively to schema 7; review exported
  Room schemas v1–v7 and, on the exact candidate tree, verify fresh v7 schema parity, encrypted records and
  relationships, query-plan index use and injected-failure rollback without destructive fallback. Attach dated
  source-bound receipts.
- [ ] Run `bash scripts/validate-docs-parity.sh` against the exact candidate tree.
- [ ] Backup formats v1–v3, exact limits, attachment and typed-item/passkey preservation,
  wrong-password/tamper/cancellation/cleanup/rollback, and large-data boundary tests pass.
- [ ] English/Arabic resource and plural keys/placeholders are complete and enforced by an allowlist-aware validator.
- [ ] No debug logging, simulated success, fake repository, unsupported product claim, or placeholder contact is in a
  production path.

## Functional verification

- [ ] Fresh launch, vault creation, failed creation, unlock, failed unlock throttling, lock, restart, background lock,
  and inactivity lock pass on Android and Desktop.
- [ ] Credential create/edit/delete, custom fields, long Unicode/RTL input, folders, tags, favorites, search, filters,
  sorting, password history, generator, and health workflows pass.
- [ ] Attachment select/import, metadata, multiple files, rename, preview/open, export, duplicate names, delete,
  credential cascade, source disappearance, corruption, cancellation, provider failure, size/count limits, backup,
  restore, and temporary-plaintext cleanup pass on each supported platform.
- [ ] Backup create, preview, cancel, wrong password, corrupt file, unsupported version, restore, and post-restore
  unlock pass.
- [ ] Empty, loading, error, in-flight/disabled, and large-vault states pass for each reachable screen.
- [ ] Compact/medium/expanded widths, light/dark themes, large fonts, IME/insets, mouse/keyboard focus, semantics,
  and screen-reader labels pass.
- [ ] Android screenshot protection, clipboard ownership/expiry, Storage Access Framework, rotation, and process
  recreation pass on a device/emulator.
- [ ] Desktop resize/minimize/restore, shortcuts, menu/tray, clipboard, focus/minimize concealment, and file dialogs
  pass in a graphical session.
- [ ] Candidate-matched `ui-test-actions` v5.4.3 reports pass on the installed Android test build, the iOS
  Simulator build in `ios-linux/darwinkit`'s x86sim (smoke and `mode=full`), and the packaged Windows and Linux builds, all on Linux/Windows GitHub runners. Record
  the date, source and artifact identities and archive each row's JUnit and UI evidence. macOS ARM64/Intel packages
  are cross-built with `ios-linux/darwinkit` packaging and `rcodesign`, and verified structurally on Linux
  ([Apple on Linux CI](docs/APPLE_ON_LINUX_CI.md)); exercise
  their UI on a Mac by hand. Verify signed installer upgrade and uninstall separately.
- [ ] If shipping companion features, qualify the distributed CLI launchers and real broker clients, signed browser
  registration/pairing/uninstall, and any Apple extension targets claimed for the candidate. Record fixture and
  unit evidence independently of these installed paths.

## Security and publication

- [ ] Independent security review and penetration test are complete for the release candidate.
- [ ] Publisher identity, license, third-party notices, privacy terms, support address, and private vulnerability
  disclosure channel are verified.
- [ ] Android signing material and Desktop signing/notarization credentials are stored only in the publisher's secret
  infrastructure.
- [ ] Store declarations match the submitted build's data handling, including enabled sync or HTTPS breach providers,
  import/export formats, local attachment workflows, and opt-in biometric and camera permissions.
- [ ] Recovery limitations are prominent: forgotten master passwords cannot be recovered and backups require their
  independent passwords.
- [ ] The final changelog contains only verified shipped behavior.

## Current repository-external blockers

- Physical Android and iOS devices are required for biometric prompt, lockout, lifecycle, process-recreation, and
  enrollment-invalidation evidence; source/host/simulator compilation cannot prove those OS behaviors.
- Real Android device/emulator interaction is required for instrumentation and accessibility evidence.
- A human Desktop interaction/accessibility matrix and publisher-owned signing infrastructure are required for
  release packages. Publisher and store IDs, production signing, and GitHub secret scanning and push protection are tracked in
  [#232](https://github.com/Apdelrahman1911/passvault/issues/232).
- The Apache-2.0 license is present, but publisher identity/support/security contacts and an independent security
  report still require external verification.

On 2026-12-03, `.github/dependabot.yml` was absent, so scheduled Dependabot version PRs were disabled.
`automated-security-fixes.enabled=false` confirmed automatic security PRs were disabled. The
`vulnerability-alerts` endpoint returned HTTP 204 (alerts enabled). GitHub secret scanning and push protection
were disabled in the same snapshot and require owner action under #232.
