# Testing

Last reviewed 2026-12-03.

Use JDK 17 and the checked-in Gradle wrapper. `gradlew test` is a repository-owned aggregate task that depends on all
Desktop/JVM and Android host-test tasks; it must not be replaced by Gradle's ambiguous unqualified selector.

## Main commands

```bash
./gradlew test
./gradlew detekt
./gradlew verifyStaticAnalysisCoverage
./scripts/run-security-analysis.sh
bash scripts/validate-docs-parity.sh
./gradlew check
./gradlew check -x detekt
./gradlew verifyDependencies
./gradlew :app-android:assembleDebug
./gradlew :app-android:verifyDebugComposeResources
./gradlew :app-android:verifyAndroidApplicationIdentities
./gradlew :app-android:verifyAndroidR8Policy
./gradlew :app-android:assembleRelease
./gradlew :app-android:lintRelease
./gradlew :app-desktop:compileKotlinDesktop
./gradlew :app-desktop:stageDesktopBiometricBridge :app-desktop:desktopTest
./gradlew :app-desktop:createReleaseDistributable
./gradlew :app-desktop:packageReleaseDistributionForCurrentOS
./gradlew :core:designsystem:compileKotlinIosSimulatorArm64 :shared:compileKotlinIosSimulatorArm64
./gradlew :shared:linkDebugFrameworkIosSimulatorArm64
./gradlew help --warning-mode all
```

On macOS, Android Studio with the Kotlin Multiplatform plugin discovers the `PassVault` Xcode scheme after Gradle
sync. Select that run configuration and an iOS simulator. The same host can be checked directly with Xcode:

```bash
xcodebuild -project iosApp/iosApp.xcodeproj -scheme PassVault \
  -configuration Debug -destination 'generic/platform=iOS Simulator' build
./scripts/validate-ios-build-identities.sh
```

On Windows, verify the packaged runtime after creating the release image:

```powershell
.\scripts\smoke-test-desktop-release.ps1 -TimeoutSeconds 30
```

During the protected production-signing flow only, bind the signed bridge bytes before packaging installers:

```powershell
.\scripts\update-desktop-biometric-checksum.ps1 `
  -RuntimePath app-desktop/build/compose/binaries/main-release/app
```

Run focused suites while editing, for example:

```bash
./gradlew :core:crypto:desktopTest
./gradlew :core:database:desktopTest
./gradlew :feature:unlock:desktopTest
./gradlew :app-desktop:testDesktopBiometricBridge
```

## Static security analysis

Every aggregate Detekt task depends on `verifyStaticAnalysisCoverage`. The verifier inventories each included
project's `src/` tree and the root Gradle scripts, enforces the reviewed per-module floors in
`.github/security-analysis/coverage-baseline.json`, and rejects Kotlin files outside those configured roots.

`scripts/run-security-analysis.sh` downloads OpenGrep 1.29.0 for the current supported host, verifies the pinned
SHA-256 before execution, validates the local rules and their synthetic fixtures, and requires a known-bad canary to
be detected. It then scans the exact inventoried Kotlin, Swift, native, and automation source set. Findings, analyzer
errors, missing targets, and new parser failures all fail closed. Five current Kotlin parser limitations are accepted
only while the affected file hashes remain unchanged; review the file and analyzer output before changing that list
or lowering any coverage floor.

## Coverage intent

- Crypto: round trip, wrong key, tamper, nonce uniqueness, KDF bounds, domain separation, cancellation, and sizes.
- Database/repositories: real Room plus real crypto, raw-row confidentiality, locked access, relationships,
  transactions, counts, corrupt rows, startup `quick_check`, WAL handling, migration failure, and byte-exact
  non-destructive recovery with rollback.
- Backup: round trip, wrong password, tamper/truncation/version/limits, referential integrity, preview, and rollback.
- Presentation: validation, rapid submit, cancellation, errors, lock cleanup, filters/sort, and settings persistence.
- Platform: clipboard ownership, lifecycle lock, screenshot flag, file pickers, focus/IME, graphical behavior, native
  biometric ABI/integrity loading, macOS metadata/path/error invariants, Windows envelope crypto/tamper,
  credential-identity and temporary-inventory invariants, prompt serialization, cancellation, and focus-lock
  coordination. iOS simulator tests also cover protected-data notification deduplication, fail-closed recovery,
  runtime teardown ordering, Room WAL checkpoint/close, and preservation of `NSFileProtectionComplete`.

Shared fakes must deep-copy sensitive arrays/models and represent failure/lock behavior. Tests should assert domain
behavior rather than private implementation detail.

## Test evidence and qualification

The current Room schema is v7. For candidate verification, cover each supported v1–v6 upgrade to v7, fresh install
against the exported v7 schema, query-plan expectations, data preservation and injected-failure rollback.
The 2026-09-03 v1–v5 test results are recorded in the [audit ledger](PRODUCTION_READINESS_AUDIT.md#verification-command-log).

The native UI workflow pins `ui-test-actions` to `v5.7.3` (`96e02df01030533adb06d64368ab1a5dbdc2b405`).
It runs four rows: Android, iOS, Windows and Linux. No row uses a macOS runner. Android installs an APK on a
disposable emulator. iOS builds the arm64 Simulator app with darwinkit's xtool on `ubuntu-24.04` and installs it on an
iPhone 17 Pro (iOS 27.2) in x86sim. The session uses the `ios-backend: x86sim` driver. Desktop launches the
packaged release app image. Since v5.4.3 the ui-test-actions x86sim backend handles
the pasteboard and secure-field entry itself
([ui-test-actions#130](https://github.com/ui-test-actions/ui-test-actions/issues/130)). darwinkit's
`collect-x86sim-crashes.sh` fails the row on any PassVault crash report from the session. The workflow validates
the client's outcome and saves per-row JUnit and sanitized UI evidence. PRs run smoke mode, scheduled runs use full
mode, and manual dispatch can select the mode and platform. Native macOS Desktop UI automation has no Linux
equivalent. macOS Desktop packages are checked structurally ([Apple on Linux CI](APPLE_ON_LINUX_CI.md)).

| Date | Evidence | Scope |
|---|---|---|
| 2026-09-03 | Repository test aggregates | 1,277 Desktop/JVM and Android host tests. The recorded clean `check` added 554 iOS simulator tests, for 1,831 total without failures, errors or skips. |
| 2026-12-03 | Main CI at `3c207d54` | Baseline build and test jobs included Android builds, Desktop compilation/unsigned macOS packaging, iOS framework link and dependency verification. [CI run](https://github.com/Apdelrahman1911/passvault/actions/runs/47087005630) |
| 2026-12-03 | Companion CI at `cd5706bd` | Browser, native messaging and sync-server fixture/process suites. The browser smoke used a fixture broker. [Companion run](https://github.com/Apdelrahman1911/passvault/actions/runs/47079232356) |
| 2026-12-03 | Native UI at `cd5706bd` | All six UI rows passed with `ui-test-actions` v4.5.4 on installed mobile test builds and Desktop app images. [Native UI run](https://github.com/Apdelrahman1911/passvault/actions/runs/47079232373) |
| 2026-12-03 | Native UI workflow source review | The v5.0.0 pin and six rows are present. Candidate-matched installed v5.0.0 reports remain to be recorded. |

Host, unit, fixture and artifact build results cover the tested code and inputs. Installed UI evidence covers the
executed scenarios and exact test artifacts. Validate signed candidate installer upgrade/uninstall, store builds,
browser registration and physical hardware separately. A Desktop launch from Gradle exercises the development
runtime. Verify the release launcher from `:app-desktop:createReleaseDistributable` using the platform package
smoke path. The 2026-07-29 Windows release image remained running for 30 seconds. Interactive focus and
file-dialog behavior still require a graphical session.

`verifyAndroidR8Policy` ensures that the IonSpin package is the only PassVault-specific keep boundary and rejects its
former package-wide warning suppression. It does not prove JNA linkage. Before narrowing that conservative rule, run
the production engine's Argon2id known-answer, randomness, BLAKE2b, AEAD round-trip/tamper, vault, attachment, and backup
paths from an installed minified Release artifact on the supported Android ABIs. A successful R8 compile or mapping
inspection alone is not runtime evidence.

Issue #132 cannot be fully runtime-verified in the simulator. On a passcode-enabled physical iPhone, exercise at
least 20 lock/unlock cycles, including a committed write immediately before lock and forced database activity while
locked. Confirm the privacy cover never reveals content, the app resumes without restart, the write remains durable,
WAL growth is bounded, and Instruments shows no leaked controllers, observers, or database handles.

Touch ID and Windows Hello cannot be security-validated by an unauthenticated CI runner. Follow the physical matrix
in `DESKTOP_BIOMETRIC_UNLOCK.md` on installed signed packages. At minimum validate enable, restart unlock,
cancellation, lockout/recovery, invalidation/reset, disable/re-enable, password change, restore, focus loss, minimize,
shutdown during a prompt, and update/install behavior. Confirm the candidate key is rejected after protected platform
material is removed or replaced.

Android `check` depends on `:app-android:verifyDebugComposeResources` and application-identity validation. The
package check opens the generated APK and
fails if the shared design-system Compose string bundle was not merged into Android assets.

## CI trust boundary

Pull-request jobs have read-only repository permissions, and every CI checkout
uses `persist-credentials: false` before repository-controlled Gradle or scripts
execute. Tests publish their raw HTML/JUnit output only as an `always()` artifact;
CI does not grant a build job `checks: write` or feed PR-controlled XML to a
privileged reporting workflow. The `Run Tests` result remains an input to the
fail-closed `CI Gate` status. Validate this policy with
`ruby scripts/validate-ci-workflow-security.rb`.

Repository settings were inspected through the GitHub API on 2026-09-03.
`main` and `testing` required strict, GitHub-Actions-owned
`Validate Gradle Wrapper` and `Run Tests` checks plus one approving review;
`release` required neither status checks nor reviews. This differs from
`scripts/configure-release-branches.sh`, which declares `CI Gate` as the
intended required check. Treat that difference as externally managed
configuration drift; reviewing this file does not prove that the settings
still match, and changing them requires repository-owner authorization.

### Repository security settings verified 2026-12-03

| Control | Verified state |
|---|---|
| Dependabot vulnerability alerts | Enabled. `GET /repos/Apdelrahman1911/passvault/vulnerability-alerts` returned HTTP 204. |
| Dependabot automatic security PRs | Disabled. `automated-security-fixes.enabled=false`. |
| Dependabot scheduled version PRs | Disabled. `.github/dependabot.yml` is absent. |

GitHub secret scanning and push protection were disabled in the same repository settings inspection. The owner
controls them under [#232](https://github.com/Apdelrahman1911/passvault/issues/232). The OpenGrep gate runs inside
the repository and complements these GitHub controls.

Do not disable tests, add `|| true`, accept flaky retries as success, or use a static-analysis baseline to hide new
findings. Never place real credentials or backups in fixtures or test output.
