# Safari on macOS

Run the workspace build and use Xcode's Safari Web Extension converter on dist/safari. Include SafariWebExtensionHandler.swift in the native extension target. Set the NSExtensionPrincipalClass to $(PRODUCT_MODULE_NAME).SafariWebExtensionHandler. Sign the containing app and extension with the same production team. Grant both the same registered App Group entitlement and set PassVaultAppGroup in the extension Info.plist to that identifier.

The desktop broker must register the App Group Mach service named <group>.broker, implement PassVaultBrowserBroker and verify the connecting process audit token against the signed extension bundle identifier and team before accepting requests. Isolate broker sessions by verified caller and Safari profile. The native handler forwards bounded JSON envelopes. Return JSON null for an acknowledgment with no reply. For asynchronous encrypted events (including lock), the containing app dispatches messages to its signed extension using SFSafariApplication and the background native port. Desktop initiates first pairing and must independently confirm the six words.

The unsigned web resources and handler require a containing app and broker to run. Validate sandbox entitlement lookup, rejection of foreign processes, profile isolation, push delivery, disconnect, and lock on signed macOS builds.
