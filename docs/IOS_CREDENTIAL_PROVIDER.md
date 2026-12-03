# iOS credential provider integration

The source is staged for Phase 3. The current PassVault scheme builds the containing app alone. Enable the extension when the host cutover, extension-safe vault facade and signing profiles are available together.

## Xcode and signing

1. In `iosApp/iosApp.xcodeproj`, add an iOS AutoFill Credential Provider Extension named `PassVaultCredentialProvider`. Use Swift, iOS 18.5, Swift language mode 5 and the containing app’s device families. Remove template controller and storyboard references. Set `PRODUCT_MODULE_NAME` and `PRODUCT_NAME` to `PassVaultCredentialProvider`, `APPLICATION_EXTENSION_API_ONLY=YES`, `SKIP_INSTALL=YES`, `GENERATE_INFOPLIST_FILE=NO` and `INFOPLIST_FILE=PassVaultCredentialProvider/Info.plist`. Inherit the containing app’s build and marketing versions from `Configuration/Config.xcconfig`.
2. Add all five Swift sources from `PassVaultCredentialProvider` to the extension’s Compile Sources. Add the English and Arabic Localizable.strings and InfoPlist.strings as localized variant groups in Copy Bundle Resources. Use the plist and entitlements as build inputs only. Link AuthenticationServices, Security, LocalAuthentication, SwiftUI, UIKit and the extension-safe KMP framework. Run Xcode’s extension-safe API checks on every dependency.
3. Add the extension target dependency to PassVault and embed its signed product in the containing app’s **Embed App Extensions** Copy Files phase (destination PlugIns). In the Developer portal create explicit app IDs for both hosts and both extensions. Enable AutoFill Credential Provider and assign the corresponding registered App Group for each pair. Enable Keychain Sharing in Xcode. Generate development and distribution provisioning profiles for each ID and its capabilities. Sign the app and embedded extension with the same team and a compatible profile for each bundle ID.

| Setting | Debug | Release |
| --- | --- | --- |
| Host ID | com.passvault.ios.debug | com.passvault.ios |
| Extension ID | com.passvault.ios.debug.CredentialProvider | com.passvault.ios.CredentialProvider |
| Extension CODE_SIGN_ENTITLEMENTS | PassVaultCredentialProvider/Provider.Debug.entitlements | PassVaultCredentialProvider/Provider.entitlements |
| App Group | group.com.passvault.ios.debug.provider | group.com.passvault.ios.provider |
| Shared Keychain group | $(AppIdentifierPrefix)com.passvault.ios.debug.provider | $(AppIdentifierPrefix)com.passvault.ios.provider |

4. Set the host’s configuration-specific entitlements to include its existing private Keychain group first, its provider Keychain group second, its App Group, complete default data protection and the Boolean AutoFill Credential Provider entitlement. The supplied extension entitlement files contain only their dedicated shared groups. Use the actual profile App Identifier Prefix including its trailing dot. Check the expanded ProviderAppIdentifierPrefix in the built extension plist.
5. Inspect both archived executables with `codesign -d --entitlements :- <bundle>` and both profiles with `security cms -D -i <bundle>/embedded.mobileprovision`. Compare the signed application identifier, groups, AutoFill entitlement, team and default protection against the table. Verify the principal class and three credential capabilities in the archived PlugIns plist.
6. Add an iOS Unit Testing Bundle named `PassVaultCredentialProviderTests` to the Test action. Compile the same five Swift files and `PassVaultCredentialProviderTests/ProviderTests.swift` directly into that test target. Link the same Apple frameworks. The test bundle uses injected leases and temporary directories. Run on a passcode-protected device for file protection assertions. Example after wiring, from the repository root:

```sh
xcodebuild test -project iosApp/iosApp.xcodeproj -scheme PassVault \
  -destination "platform=iOS,id=$DEVICE_UDID" -only-testing:PassVaultCredentialProviderTests
```

## Host and facade contracts

- Set `ProviderDependencies.makeBackend` in the **extension process** during composition, e.g. change its initializer to construct the linked facade. The staged default requests interaction. Supply the exact migrated schema and bind the authenticated vault UUID to the supplied DB. Open only existing, schema-compatible files. The extension never creates a schema or runs migrations.
- Invoke `hostCutover` from the host. Under its exclusive lock quiesce all writers, checkpoint WAL, close all handles and snapshot Application Support/PassVault/passvault.db to a protected, backup-excluded staging location. Check SQLite integrity, schema version and authenticated vault identity. Publish the verified DB in Provider/passvault.db, protect the DB and every existing WAL, SHM and journal, then return from the migration closure. The coordinator publishes Provider/ready-v1.json by rename. On interruption before the marker, the private DB is authoritative. Recover or discard staging under the lock and retry. After publication both processes use the group DB. Remove the private copy only after verified cutover. Never unlink or replace the shared lock inode while either process can use it.
- Default protection applies to both targets. Apply and verify `ProviderLayout.protect` on staging, directories and newly created SQLite sidecars, including on reopen. Use the same exclusive coordinator for host modifications affecting records, key material or authority. A future schema upgrade needs an exclusive host transition with a new cutover UUID. The v1 coordinator admits one migrated vault per directory.
- On host lock or key removal persist the vault generation bump with `hostRevoke` before acknowledging revocation. A busy lock means retry. Close local handles immediately. The extension polls while active and checks the marker under flock through system handoff. A timed-out, canceled or revoked request discards its lease. Treat an inaccessible protected file as locked.
- Enroll a shared Keychain VEK only after host reauthentication and explicit biometric opt-in. Remove the item on opt-out, vault replacement or removal. Unlock must authenticate vault metadata with the supplied key or password before creating a lease. Each lease owns and wipes its key/derived buffers and invalidates all handles in closeAndWipe. SwiftUI and system credential APIs use managed strings whose internal copies cannot be explicitly zeroed.
- The facade matches Apple domain and URL identifiers to validated bindings. Preserve exact scheme, port and authorized domain semantics. Return at most 20 eligible accounts. Read the exact current identity and resolve, sign or update its counter in a transaction. Use a read-only, nonprompting lookup for hasRecord. Return staleIdentity on deletions and mismatches. Generate TOTP only at selection. Pass the OS hash directly to assertion signing or registration. Register only supported algorithms, reject matching excluded IDs with excludedCredential, and commit the key and identity before returning attestation. Use bounded synchronous release operations.
- Store a versioned encrypted outbox row in the host DB. Implement VaultOutboxTransactions and VaultOutboxRow using the facade’s database transaction and authenticated metadata encryption. Call TransactionalIdentityOutbox.update(row:_:) with the same row/transaction as every identity change. Record deletions with delete, and vault removal or opt-out with setOptIn(false,vault:). Preserve opaque globally unique record IDs. When enabling suggestions, explain that the OS receives service, account labels and public passkey identifiers outside the encrypted vault. Seed only opted-in records.
- Construct one CredentialIdentityOutbox worker in the host. Drain after commit, at launch and when AutoFill becomes available. Retry failures on the next wake. A disabled store keeps changes pending. The worker persists its in-flight flag before calling Apple and acknowledges only success. Interrupted batches or edits racing delivery trigger full replacement.

## Physical-device acceptance matrix

Run with synthetic accounts on iOS 18.5 and a current supported iOS version. Record OS/device, app build, bundle configuration and pass/fail for each row. Enable PassVault under Settings → General → AutoFill & Passwords.

| Exercise | Expected result |
| --- | --- |
| Install Debug and Release side by side, enroll different vaults | Independent group files, keys and suggestions. Neither build unlocks the other vault. |
| Interrupt the host before and after marker publication with pending WAL edits | Pre-marker extension requests interaction. Host recovers one authoritative DB with all committed records. Cold start uses the marked DB. |
| Inspect DB, marker, journal, newly recreated WAL/SHM and staging files | Complete protection, backup excluded. Access fails during protected-data loss. |
| QuickType password and TOTP, picker with two accounts, rollover | Unlock and select the correct service/account. Only the selected password or current code is delivered. Silent QuickType requests never prompt directly. |
| Delete, edit service or change vault between suggestion and redemption | Stale identity rejected. A generation bump aborts outstanding requests. |
| Safari passkey creation and assertion against a test RP | Confirm RP/account. Verify the returned signature against the OS hash and stored public key. Check allowlist, excluded IDs, unsupported algorithms, failed commit and account selection. |
| Cancel unlock/picker, background, lock device, wait over 30 seconds | Exactly one terminal response, cleared picker and fresh authentication on retry. Check lock during biometric prompt and final release. |
| Change biometric enrollment, remove passcode, retry with master password | Shared biometric key unusable. Master-password fallback works when protected data is available. Reenrollment requires explicit host approval. |
| Edit/delete concurrently in host, terminate host during identity save/remove, then opt out or remove vault | Restart repairs suggestions, purges removed identities and preserves concurrent changes. Other opted-in identities remain available. |
| Use Arabic and English, large text and VoiceOver | RP, account, confirmation, cancel and unlock controls remain readable and actionable. |
