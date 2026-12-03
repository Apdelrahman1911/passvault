# PassVault desktop native messaging

Ship this directory as a unit in a protected, stable installation path with Node.js 22+
available on the browser host's trusted PATH. Use the signed desktop distribution.
The browser executes the POSIX or Windows launcher in this package. The launcher
only opens an existing IPC connection. The desktop process owns the database.

## Package and register

Populate `manifests/profiles.json` before signing. Chrome and Edge each need their
assigned store ID for production and the actual unpacked build ID for development.
Null entries disable registration for that browser/profile. Firefox production uses
the checked-in Gecko ID. Configure the development extension build with the matching
development Gecko ID. Packaging must keep all development IDs distinct from production.

Run as the desktop user. For example:

    installer/install.sh --browser firefox --mode production
    installer/install.ps1 --browser all --mode development --dry-run
    node installer/install.mjs --browser all --mode production --manifest-dir /absolute/test-dir
    node installer/install.mjs --browser all --manifest-dir /absolute/test-dir --uninstall

The defaults are all browsers and production. A per-user registration selects one
mode for each browser. Installing another mode replaces that registration atomically
per file. Uninstall before relocating the package. A custom directory places each
manifest in its own browser subdirectory and bypasses Windows registry operations.

| Platform | Per-user registration |
| --- | --- |
| Linux | Chrome and Edge use `$XDG_CONFIG_HOME/{google-chrome,microsoft-edge}/NativeMessagingHosts` (default `~/.config`). Firefox uses `~/.mozilla/native-messaging-hosts`. |
| macOS | Under `~/Library/Application Support`, use `Google/Chrome/NativeMessagingHosts`, `Microsoft Edge/NativeMessagingHosts`, or `Mozilla/NativeMessagingHosts`. |
| Windows | Under `HKCU\Software`, use `Google\Chrome`, `Microsoft\Edge`, or `Mozilla`, followed by `\NativeMessagingHosts\com.passvault.native_messaging`. The default value points into `%LOCALAPPDATA%\PassVault\NativeMessagingHosts\<browser>`. |

## Desktop broker integration

On Unix, bind `~/.passvault/native-messaging/broker.sock`. Use a canonical
absolute path, a user-owned 0700 directory and a user-owned 0600 socket. Both
processes may agree on another directory via `PASSVAULT_SOCKET_DIR`.
On Windows, create `\\.\pipe\passvault-native-messaging-<SID>` with the current
Windows account SID, an explicit user-restricted DACL, local-only access and
first-instance protection. The broker creates and secures the pipe. The launcher
derives the SID with the system whoami.exe and connects as the browser user.

The IPC stream uses the browser's native-endian four-byte unsigned byte count
followed by a UTF-8 JSON object of up to 65,536 bytes. Both directions preserve
the original bytes. A partial frame or blocked write has a 15-second deadline.
Browser EOF half-closes the socket and allows 15 seconds for final responses.
An absent desktop returns one framed `{"error":"desktop_not_running"}`.

Caller arguments are spoofable. Browser manifests select one ID, and launcher
arguments are checked against packaged identities. The broker must enforce the
actual profile, mode and allowlist, authenticate the OS peer where available,
and perform Noise XX, pin verification and encrypted envelope validation.
The relay carries encrypted frames unchanged, including brokered clipboard, candidate paging, and passkey requests. Implement application verbs and capability negotiation in the desktop broker using the [browser interoperability contract](../../browser-extension/README.md#broker-interoperability).
See [Safari packaging](manifests/safari.md) for the App Group transport.

Run `node --test test/*.test.mjs` from this directory. For release, exercise
registration, browser-launched Node resolution, pairing and uninstall with
each signed browser package on its target OS.
