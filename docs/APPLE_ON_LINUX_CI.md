# Apple CI on Linux (no macOS runners)

PassVault builds, tests, packages, signs and releases every Apple artifact on
GitHub-hosted `ubuntu-24.04` runners. `.github/workflows/` contains no `macos-*`
runner. This page is the operating reference for that pipeline.

## Stack and pins

All pins live in [`ci/apple-linux/tools.lock`](../ci/apple-linux/tools.lock) (SHA-256 for
every download, 40-character commits for every Git source) and are installed by
[`scripts/apple-linux/install-tools.sh`](../scripts/apple-linux/install-tools.sh).

| Component | Pin | Role |
|---|---|---|
| `xtool` | `ios-linux/xtool` release `xtool-280c93a8c` | Swift/SwiftUI host build, asset catalogs, storyboards, `.app`/`.ipa` bundling and ad-hoc signing |
| `kotlin-linux-apple` overlay | `ios-linux/ios-linux-qualification@b4708e03` (file manifest `ci/apple-linux/kotlin-linux-apple.sha256`) | Kotlin/Native `ios_arm64` / `ios_simulator_arm64` on a Linux host: Room KSP, libsodium cinterop, framework and test-executable links |
| `x86sim` | `v0.11.0-wave-l.3` AppImage, iOS runtime `24B8117` | iOS 27.2 Simulator on Linux x86_64 (runs the real arm64 simulator binaries) |
| `actool` | `ios-linux/x86sim@e11e03e4` `tools/dev/actool`, built with Swift 6.4.3 | Asset catalog compiler used by xtool |
| `ui-test-actions` | `v5.4.1` (`fe84ef42`) with `ios-backend: x86sim` | Native UI E2E on the x86sim iPhone |
| `rcodesign` | `0.29.0` | Mach-O/`.app`/`.ipa` signing and Apple notarization on Linux |
| LLVM | Ubuntu `clang-20`/`lld-20`/`llvm-20` | Darwin-targeting C/ObjC compiler and `ld64.lld` |
| Temurin | `jdk-17.0.21.1+2` Linux x64 and macOS aarch64/x64 | Cross-`jlink` of the macOS desktop runtime |

Ubuntu runner preparation (swap, LLVM, Swift, x86sim host settings) is
[`scripts/apple-linux/setup-runner.sh`](../scripts/apple-linux/setup-runner.sh), and the
whole Apple setup is the local composite action
[`.github/actions/apple-linux-setup`](../.github/actions/apple-linux-setup/action.yml).

## Private Apple inputs (Xcode 27.2, build 27B52)

The SDKs (iPhoneOS, iPhoneSimulator, MacOSX), the Swift and Clang toolchain resources,
`XCTRunner.app` and `XcodeSystemResources.pkg` come from Apple's Xcode and are never
committed, cached in plaintext, or published.

* They are stored as one age-encrypted OCI artifact in the **private** GHCR package
  `ghcr.io/apdelrahman1911/passvault-xcode-inputs`, pinned by digest in
  [`ci/apple-linux/inputs.lock`](../ci/apple-linux/inputs.lock).
* Only the public age recipient is committed
  ([`ci/apple-linux/age-recipient.txt`](../ci/apple-linux/age-recipient.txt)). The
  identity is the repository Actions secret `APPLE_INPUTS_AGE_IDENTITY`; no copy exists
  anywhere else.
* Jobs pull with `GITHUB_TOKEN` (`packages: read`), verify the ciphertext SHA-256 from the
  lock, decrypt with the secret, verify the SDK and package SHA-256s and the Xcode
  version/build from the manifest
  ([`scripts/apple-linux/fetch-apple-inputs.sh`](../scripts/apple-linux/fetch-apple-inputs.sh)),
  and delete the plaintext at the end of the job.
* Workflows never use `pull_request_target`. Fork pull requests receive no secrets, so
  Apple jobs stop with exit 78 and a clear message instead of running with partial inputs.
* The package grants **Read** to `Apdelrahman1911/passvault` under
  *Package settings → Manage Actions access*. Anonymous pulls are refused (HTTP 401/403),
  checked with
  [`scripts/apple-linux/assert-ghcr-anonymous-denied.sh`](../scripts/apple-linux/assert-ghcr-anonymous-denied.sh).

### Why a companion repository stages the inputs

GHCR gives a package pushed with `GITHUB_TOKEN` the visibility of the pushing
repository, and a public package can never become private again. PassVault is public,
so the one-time macOS harvest runs in the private companion repository
`Apdelrahman1911/passvault-apple-inputs`, whose packages are private. The publish script
refuses to upload ciphertext unless a probe push is anonymously denied first.

The package name **`passvault-apple-inputs`** under this account is permanently public
(an earlier probe from this repository created it; it contains only a probe blob and no
Apple content). Never push to that name.

### Refreshing the inputs (manual, rare)

Only needed for a new Xcode/SDK qualified by `ios-linux/ios-on-linux`.

1. In the companion repository, update `tools.lock`/the harvest script for the new
   Xcode, then run its `stage` workflow (a GitHub-hosted macOS runner with that Xcode).
   It runs [`scripts/apple-linux/harvest-xcode-inputs.sh`](../scripts/apple-linux/harvest-xcode-inputs.sh)
   and [`scripts/apple-linux/publish-apple-inputs.sh`](../scripts/apple-linux/publish-apple-inputs.sh),
   which checks anonymous denial before and after upload.
2. Download its `apple-inputs-lock` artifact and commit it as `ci/apple-linux/inputs.lock`.
3. Run `scripts/apple-linux/assert-ghcr-anonymous-denied.sh` on the new tag and digest.

This is the only step that touches macOS, and it is not part of this repository's
workflows.

## Jobs

| Workflow / job | What runs on `ubuntu-24.04` |
|---|---|
| CI / *iOS Compile and Unsigned Release Link* | `validate-ios-build-identities.sh` (pbxproj resolution, no Xcode); `iosSimulatorArm64` compile with Room KSP and libsodium cinterop; `./gradlew --stop`; `linkReleaseFrameworkIosArm64` with `--no-daemon --max-workers=1`, a 2 GiB Gradle heap and an out-of-process 5 GiB Kotlin/Native linker, plus swap; structural framework check. Every required task must execute: `SKIPPED` fails the job ([`run-ios-gradle.sh`](../scripts/apple-linux/run-ios-gradle.sh)). |
| CI / *iOS Simulator Tests (x86sim)* | xtool Debug simulator app; Kotlin/Native `test.kexe` links; x86sim boot; two launches with crash-report checks; `.kexe` tests via `x86sim spawn`. |
| CI / *Package Desktop macOS* | Cross-`jlink` `.app` for arm64 and x64, ad-hoc signed with `rcodesign`, shipped as `.zip` and verified structurally. |
| CI / *iOS Device IPA (xtool, unsigned)* | Release `ios_arm64` link and xtool iPhoneOS build of the unsigned `.ipa`, dSYM and linker map; live libsodium symbols in the map; `.xcarchive` layout assembled with a placeholder team. |
| Native UI tests / *UI / ios* | ui-test-actions `ios-backend: x86sim` drives the xtool-built app (smoke and `mode=full`). |
| Testing Release / *desktop-macos* | Unsigned arm64/x64 candidate `.app` and UDIF DMG; the frozen app image is verified structurally (Mach-O slices, minimum OS, ad-hoc Hardened Runtime signature), not launched. |
| Release / *build-desktop-macos* | Developer ID signing of the promoted image with `rcodesign`, UDIF DMG, notarization through the App Store Connect API key, stapling. |
| Mobile Store Release / *ios* | Store-identity xtool build, App Store signing, `.xcarchive` assembly, artifact verification, REST upload, TestFlight distribution (below). |
| Mobile Store Release / *promote-ios* | TestFlight/App Store promotion and store assets through the App Store Connect API (fastlane, no Apple tooling). |
| Store Screenshots / *ios* | Store-simulator build captured on x86sim iPhone 17 Pro Max and iPad Pro 13-inch (M5), `fidelity high`, in `en-US` and `ar-SA`. |

### iOS App Store build and upload

1. The runner guard rejects self-hosted runners and hosts with less than 15 GiB of RAM.
   `stage-apple-signing-identity.sh` stages the Apple Distribution PKCS#12. The password
   arrives on standard input, never argv. The staged certificate SHA-1 must equal
   `IOS_DISTRIBUTION_CERTIFICATE_SHA1`. The App Store profile is unwrapped with
   `openssl cms`, and its team, application identifier, `get-task-allow=false`,
   `beta-reports-active=true`, expiry and `DeveloperCertificates` are checked.
2. `build-ios-app.sh device` builds the Release iPhoneOS app with xtool. The marketing
   version, build number, bundle ID and `ITSAppUsesNonExemptEncryption` come from the
   candidate (`ios_settings.py`).
3. `sign-ios-ipa.sh` derives entitlements from the reviewed set
   (`iosApp/iosApp/iosApp.entitlements`) plus the profile's application and team
   identifiers. Each key must be granted by the profile. The script embeds the profile,
   signs with `rcodesign` (no timestamp, as in Xcode's iOS distribution export) and
   checks every Mach-O.
4. `assemble-ios-xcarchive.py` writes the `.xcarchive`: the signed app, dSYM and
   `ApplicationProperties`. `verify-ios-exported-artifact.sh` then runs the same artifact
   checks as the Xcode export path: signer certificate, team, profile UUID, versions,
   entitlements, export compliance, and LC_UUID agreement between archive, IPA and dSYM.
5. `upload-ios-build-to-app-store-connect.rb` creates a `buildUploads` record and uploads
   the IPA parts it is given. It then commits the MD5 checksum and polls until
   `COMPLETE`. `fastlane ios internal` runs with `distribute_only: true` because fastlane's
   binary upload needs Apple's Transporter, which has no Linux build.

### What Linux cannot prove

Read these limits before a production release:

* **First live runs.** The App Store Connect Build Uploads request and response shapes,
  production `rcodesign` signatures accepted by App Store processing, and Developer ID
  notarization were all implemented from Apple's documentation and synthetic fixtures. The
  first protected run is their first live proof.
* **Gatekeeper.** `spctl` assessment of the notarized DMG needs macOS. Check it by hand on
  a Mac before publication.
* **macOS UI.** No macOS Desktop UI automation exists on Linux.
* **Screenshot sizes.** The store-screenshot job enforces App Store pixel sizes. If x86sim
  rejects a device model, the job prints `x86sim device models`.
* **Physical devices.** Physical iPhone checks remain tracked in #35 and #132.

### Runtime attestation

x86sim runs the real `arm64` iOS Simulator binaries (Mach-O platform `iossimulator`,
`LC_BUILD_VERSION` checked by
[`verify-ios-bundle.py`](../scripts/apple-linux/verify-ios-bundle.py)) on an x86_64 Linux
host through its translation layer. CI evidence records that host honestly: it is
*attested x86sim execution on Linux x86_64*, not Apple hardware. Physical-device checks
stay tracked in issues #35 and #132.

## Reporting tool problems

File problems only in the first-party trackers and reference the issue next to any
workaround:

* xtool CLI, SwiftPM/Xcode project build, bundle packaging → `ios-linux/xtool`
* SDK harvest/layout, the kotlin-linux-apple overlay, x86sim runtime/integration →
  `ios-linux/ios-on-linux`
* ui-test-actions runner, driver, selectors, screenshots → `ui-test-actions/ui-test-actions`
