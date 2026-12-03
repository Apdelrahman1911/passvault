# Mobile widgets and shortcuts

The Android home-screen widget exposes a lock-status badge and three verbs. The staged iOS widget and App Shortcuts expose only the verbs after Xcode integration. Both launcher surfaces can outlive the app process. Treat labels and timelines as public, cached data.

## Android

`PassVaultQuickWidgetProvider` renders one fieldless presentation enum. Only a fully unlocked repository session maps to Unlocked. A new process starts Locked and transitional states map to Locked. A badge is a last-rendered observation and never authorizes access. The host receives localized fixed labels. No item title, username, password, count, TOTP value, query, vault ID or session ID crosses into RemoteViews.

The non-exported receiver is registered in the application manifest. Its provider metadata selects `home_screen`. Each control has its own immutable PendingIntent targeting MainActivity, with a namespaced action and matching allowlisted extra. MainActivity handles fresh launches and redelivery. Search and Generator enter the shared external navigation dispatcher and wait for unlock, a resumed host and a safe navigation transition. Lock invokes the repository lock path. Launcher intent extras grant no authority to read a vault.

The widget buttons are the Android launcher entry points shipped by this change. If publishing Android App Shortcuts, use the same three fixed verbs and explicit activity target. Shortcut labels, IDs, icons, intents and extras must remain independent of vault contents. Never publish item-specific dynamic or pinned shortcuts.

## WidgetKit and App Intents

Timeline entries contain a date only. Placeholder, snapshot and timeline use the same privacy-sensitive SwiftUI view. The extension supports the medium system family and needs no app group, keychain access group, vault database, shared defaults or background network refresh. The three localized App Intents bring the containing app forward and return an empty result after dispatch. Search and Generator pass fixed routes through the authenticated navigation host. Lock calls the vault repository and reports failure if the operation cannot be completed.

### Wire the Xcode targets

1. In Xcode, add a Widget Extension with an iOS 17 or later deployment target compatible with the host. Embed and sign it with the containing app. Assign a unique extension bundle ID under the effective host ID for both Debug and Release. Keep the host's store identity and signing team.
2. Use `iosApp/PassVaultWidget/Info.plist` as the extension Info.plist and `PassVaultWidget.entitlements` as its code-sign entitlements. Supply the product name, identifier, executable, marketing version and build number through the extension build settings referenced in the plist. Match host and extension versions. Keep the plist and entitlements out of Copy Bundle Resources.
3. Compile `PassVaultWidget.swift` only into the extension. Compile `QuickIntents.swift` into both targets and `QuickActionHost.swift` only into the containing app. Include both English and Arabic Localizable and AppShortcuts tables in the appropriate localized resource groups. Merge keys into existing host tables where necessary to avoid duplicate resource outputs.
4. Call `QuickActionHost.register()` on the main actor in the host App initializer. It registers the foreground App Intents dependency. The shared framework must include `IosQuickActionBridge`. Missing protected data or an unavailable runtime must fail the operation. Never link the extension to the vault runtime to bypass host startup.
5. Build the host and extension together, archive Release and inspect the embedded extension, effective entitlements and extracted shortcut metadata. On a device, exercise all three actions after cold launch, while unlocked and after background lock. Repeat with Arabic, VoiceOver, a fresh install, protected data unavailable and a stale timeline. Verify that launch previews and spoken responses contain only the fixed labels.

The Xcode project does not register the extension in this branch. The source package and plist checks can be reviewed independently of target wiring.
