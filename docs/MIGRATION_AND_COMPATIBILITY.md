# Migration and compatibility

Upgrade the installed release using the existing signing lineage and app data. Android release uses `com.passvault.android` and iOS release uses `com.passvault.ios`. Debug builds append `.debug` and have separate storage. A widget extension has a child bundle ID of its host.

Before upgrading, export an encrypted backup and verify restoration into an isolated vault. Retain the original until representative logins, folder relationships, attachment bytes and history have been checked.

## Room schema

| Transition | Data preservation contract |
|---|---|
| 1 → 2 | Add name-hash indexes to folders and tags. Existing rows carry forward. |
| 2 → 3 | Add attachment content format and storage state with legacy defaults. |
| 3 → 4 | Remove the title blind index, stage related rows during the parent-table rebuild and restore relationships. |
| 4 → 5 | Enforce the canonical folder foreign key. Move dangling pointers to the root and retain encrypted records and dependents. |
| 5 → 6 | The multi-vault integration adds encrypted item state, history and templates. Existing credential anchors remain valid without a typed row. |

A v1–v5 installation takes every intervening step supported by the receiving build. The v6 migration requires the multi-vault integration. Verify each vault's identity and contents separately. An unreadable database enters recovery. Preserve the database and associated SQLite files before authorizing a reset. Downgrade requires a backup readable by the older binary.

## Encrypted backup containers

| Format | Reader and writer behavior |
|---|---|
| `.pvault` v1 | Legacy encrypted JSON restore. Retain the passphrase and original encoding. |
| `.pvault` v2 | Authenticated binary record stream with bounded KDF parameters and ordered attachment chunks. The baseline writes v2 and reads v1/v2. |
| `.pvault` v3 | The typed-item integration selects v3 when item envelopes or passkey records exist. It authenticates counts, current state, history and templates and validates credential references. With neither present the writer uses v2. The integrated reader accepts all three. |

Choose the reader by the header. Changing the filename cannot convert an archive. A wrong passphrase, unsupported profile, truncated stream or failed authentication must stop the restore. See [Backup format](BACKUP_FORMAT.md) for v1/v2 encoding and passphrase rules.

## Import fidelity

These are interchange adapter capabilities. Confirm the receiving app exposes the adapter before exporting. CSV fidelity depends on the columns actually written by the source manager.

| Source | Representation | What to verify |
|---|---|---|
| Bitwarden | Unencrypted JSON, CSV | JSON retains folder IDs, multiple URIs and match modes, TOTP, custom fields, card/identity data and reprompt metadata. CSV flattens records. |
| 1Password | 1PUX, CSV | 1PUX retains source account/vault IDs, category, sections, URLs and supported TOTP fields. Verify documents and attachments separately. |
| KeePass / KeePassXC | Supported password-based KDBX variants, XML, CSV | Verify nested groups, protected values, custom fields and history. CSV omits much of the XML structure. Keyfile-based vaults may require another supported export. |
| Google Password Manager | CSV | Verify names, URLs, usernames, passwords and any notes column. CSV does not carry browser passkeys. |
| Apple Passwords | CSV | Check URLs, usernames, passwords, notes and OTPAuth values where present. Protect exported OTP seeds as credentials. |
| Generic | Mapped CSV, supported JSON | Map ambiguous headers explicitly. Review custom fields, duplicates and warnings. |

Preview against the intended unlocked vault. Choose skip, overwrite or keep-both and verify a sample of each imported type before retiring the source. Retained metadata alone cannot prove that a passkey or file works. Protect plaintext exports throughout import and remove temporary copies after verification.
