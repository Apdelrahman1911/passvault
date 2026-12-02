# PassVault browser extension

Use Node 24 and run npm ci, npm test and npm run package. Load the appropriate dist directory as an unpacked extension. The packages directory contains unsigned ZIPs. On Linux, npm run test:chrome runs the real Chrome smoke test in a disposable profile through the desktop native-messaging launcher and an isolated fixture broker. CHROME_BIN selects the installed Chrome executable. The broker in test/chrome is exclusively a test fixture.

## Desktop registration

Install the separately signed desktop broker first. Use python3 native-host/manage.py install BROWSER --host ABSOLUTE_PATH with BROWSER set to chrome, edge or firefox. For Chrome and Edge also supply --extension-id with the signed store ID. Firefox expects the Gecko ID in its manifest. The per-user installer verifies Unix ownership and permissions on the executable path. The Windows desktop installer must protect the executable and its parent directories with user or administrator ACLs. Remove the registration with python3 native-host/manage.py uninstall BROWSER. Safari uses its containing app and App Group Mach service as described in safari/README.md.

## Broker interoperability

The browser initiates Noise XX as the client. An unpaired broker must reject the connection unless a user started pairing in its desktop UI. The prologue is deterministic CBOR encoding of the array [1, browserFamily, installedExtensionId, "com.passvault.native_messaging"]. Family names are chrome, edge, firefox and safari. The three Noise messages carry empty payloads. The browser rejects pin changes. Pairing expires after 90 seconds. New comparison attempts are limited to three per ten minutes, including interrupted attempts.

Native messages use UTF-8 JSON. A noise or approval envelope has a type and a data string in padded standard base64. Send the approval envelope containing a Noise-encrypted 32-byte seed only after the corresponding UI approves the six English BIP39 words or verifies a saved exact peer pin. The broker must pin the extension static key only after mutual approval. Application frames use type "frame" and data containing seq (canonical unsigned decimal string starting at zero) and data (base64 of XChaCha20-Poly1305 ciphertext). The full UTF-8 native envelope and decoded ciphertext are each capped at 65,536 bytes. The broker must cap the JSON length before allocating its stdio input buffer.

HKDF-SHA256 uses the transcript hash as salt, initiator seed followed by responder seed as IKM, and ASCII PVNM1 as info. Split output into 32-byte initiator/responder keys and 16-byte initiator/responder nonce prefixes. Append big-endian uint64 sequence to the prefix. Authenticate canonical CBOR [1, handshakeHashBytes, direction, seq], with direction 0 for browser and 1 for host.

Encrypted requests contain a UUID id, verb, and a context with exact origin, tab, frame and document binding. The broker must independently enforce vault state, consent, caller pin, revision and a single-use 30-second selection lease. Display the origin and request ID in native consent. Allowed client operations are list, fill and save. A successful reply contains verb "reply", id, ok true and value. A denied reply sets ok false. An unsolicited "locked" verb closes the session. Disconnect invalidates pending approvals on both peers.

- list takes a vault ID (empty selects the default) and returns vault, vaults (id/name) and items (opaque handle/title/username/favorite).
- fill takes a selected handle, vault, fields, and action (fill, copy or display). Return only the requested field values. For totp return the current code and expiresAt in Unix milliseconds. The host retains the seed. A local RFC 6238 implementation is also available to trusted callers with an in-memory seed.
- save carries the explicitly selected form's username, password and intent. Require native confirmation, exact-origin association and explicit selection of an existing record for update.

Content scripts run only in top-level HTTPS documents. They recheck the document, selected form, action origin and visible fields before filling. Filled fields are readable by the destination site's scripts. Save is offered while the form is still available, including before navigation on password change or blur. Pairing material stored in extension IndexedDB consists of an AES-GCM-wrapped X25519 private key and a non-exportable browser-managed wrapping key. Candidate metadata, passwords and OTPs stay out of browser storage. JavaScript strings and internal browser copies are subject to garbage collection.

The passkey contract remains disabled in distributed builds until a native authenticator can attest the ceremony origin and explicit user verification. Chromium proxy events alone provide request options and an ID. The active tab cannot establish which origin initiated a ceremony.
