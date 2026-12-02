Safari on macOS dispatches native messages to the signed SafariWebExtensionHandler
in the containing app. The existing handler in browser-extension/safari forwards
the SFExtensionMessageKey JSON envelope over the App Group XPC service
`<group>.broker`. The desktop process must authenticate the caller's audit token,
team and bundle ID, then submit the envelope to the same session dispatcher as
the socket/pipe listener. Preserve per-profile sessions and the 64 KiB limit.
The signed handler and desktop service require a shared App Group entitlement.
Safari on iOS uses the mobile credential provider. The installer has no Safari
registry or JSON manifest to install.
