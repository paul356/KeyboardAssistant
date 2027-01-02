# Keyboard Assistant

An Android application for configuring BLE (Bluetooth Low Energy) keyboards.
It connects to a compatible keyboard, reads the current key layout and keycodes,
and allows the user to remap keys across multiple layers and manage macros.
Changes are synced back to the keyboard over BLE.

## Features

- Scan and connect to BLE keyboards
- View and edit key mappings across multiple layers
- Manage macros
- Persist layout changes to the keyboard via BLE GATT
- Passwords tab for listing/exporting the encrypted vault, automatic App-private encrypted snapshots, and managing records by name

## Passwords tab: encrypted vault management and backup

The Passwords tab reads the keyboard's encrypted password vault through the
optional BLE characteristics on the `0x181C` service and, when the firmware
supports it, manages records keyed by their plaintext name:

- Backup/list characteristics: `0xE102` (`PASSWORD_BACKUP_SELECT`, write-only,
  variable frame max 19 bytes: kind byte, 16-bit little-endian offset, name
  length and optional name bytes) and `0xE101` (`PASSWORD_BACKUP_DATA`,
  read-only, chunked encrypted data for the selected kind/offset). Select kinds
  are `0` raw vault metadata, `1` streamed name-list and `2` raw record by
  trimmed plaintext name (1–15 printable ASCII bytes).
- The name-list blob (kind 1) is a concatenation of `[name_len][name]` entries
  for every valid encrypted record in canonical ASCII-case-insensitive
  ascending order, with no count prefix and empty when there are no records;
  it is read from offset 0 to EOF. Record blobs (kind 2) are version 3 (`PR`,
  version 3, name length, plaintext name, 12-byte nonce, ciphertext, 16-byte
  tag) and contain no numeric record ID.
- Management characteristics: `0xE104` (`PASSWORD_ADMIN_COMMAND`, write-only,
  encrypted; one frame per write) and `0xE105` (`PASSWORD_ADMIN_RESULT`,
  read-only, encrypted; 8-byte result). Management is optional and independent
  of backup: firmware with only `0xE102`/`0xE101` still lists records and exports
  backups, while management actions are disabled with an explanation.

The page shows vault status (disconnected/scanning, loading, firmware unsupported,
uninitialized, empty, records, busy/lockout/error) and Refresh, Add Password,
Export Backup, plus per-record View details, Edit and Delete. Each record is
listed by its plaintext name and encrypted record size; details show the name,
encrypted sizes and record format metadata. The App never decrypts records and
never fetches, displays, logs or stores existing plaintext passwords.

### Name-keyed records

Records are addressed by their plaintext name at every layer; the name-list
blob, record blobs and management commands carry names only, with no numeric
record ID. Names are trimmed of leading/trailing ASCII spaces, must be 1–15
printable ASCII bytes (internal spaces allowed), and are compared ASCII
case-insensitively for uniqueness while preserving display case. The name
`meta` is reserved in every case/space variant. Duplicate Add or rename results
are rejected without modifying the vault, and the App does not silently pick
between duplicate rows. Records with missing, oversized or malformed blobs are
skipped and tracked by name internally; the UI shows how many were skipped.

### Setup, Add, Edit and Delete

- **Setup** (uninitialized vault only): masked local-password entry with
  confirmation (8–64 printable ASCII characters without spaces). The local
  password is sent once in the encrypted `SETUP` command and is not stored by
  the App. An `ALREADY_INITIALIZED` result refreshes the vault state.
- **Add Password**: name, Generate or Manual mode, four character-set checkboxes
  (`Uppercase (A-Z)`, `Lowercase (a-z)`, `Digits (0-9)`, `Symbols (!@#$...)`,
  all checked by default and the last one cannot be cleared), generated length
  8–64 (default 16), or a manual password (8–64 printable ASCII, no spaces),
  plus the local password for authorization.
- **Edit**: rename and/or replace the password. The existing password is never
  fetched or shown; rename-only re-encryption happens on the keyboard. Duplicate
  names are rejected; renaming to the record's own canonical name is allowed.
- **Delete**: confirmation shows the target plaintext name and asks for the
  masked local password.

`0xE104` commands are `SETUP`, `ADD`, `UPDATE`, `DELETE` with
`version=1`, opcode echo, flags/mode/charset mask/generated length and trimmed
name/secret lengths in a 10-byte header (max 168-byte frame). `ADD`/`UPDATE`
generation requires a nonzero character-set mask and length 8–64; manual mode
requires an 8–64 no-space printable password. `UPDATE` flags select rename
(bit 0) and/or replace password (bit 1). Results (`0xE105`) carry a status code
(OK, INVALID_ARG, BAD_AUTH and LOCKED with remaining lockout seconds when
nonzero, NOT_FOUND, FULL (storage capacity), NOT_INITIALIZED,
ALREADY_INITIALIZED, BUSY, INTERNAL, DUPLICATE_NAME, RESERVED_NAME). Commands
are serialized, writes are a single
attempt and are never automatically retried; an unknown/timeout/cancelled
outcome requires a successful Refresh before any further management command.
Failed authentication uses the keyboard's shared lockout and shows the remaining
lockout seconds for both BAD_AUTH and LOCKED.

### Local automatic backup

After every successful vault refresh/sync (or successful management reload), the
App automatically saves one encrypted snapshot in a dedicated App-private
`vault-backup` directory; no file picker or storage permission is involved.
This directory is excluded from Android Auto Backup and device transfer, and is
never written to public storage. The Passwords tab shows a concise status such
as `Local backup saved · 3 records · <timestamp>`, or a non-blocking failure
notice keeping the previous valid snapshot when a write fails. The snapshot
wraps the same v2 backup payload as explicit export plus local metadata
(`local_snapshot_schema`, `saved_at`, `record_count`, `device`,
`payload_schema_version`, `payload`) and is replaced atomically via a temp file
+ rename in the same directory.

The local snapshot contains encrypted records and plaintext record names,
device names and timestamps only; it never contains plaintext passwords or the
local unlock password, and saving it never prompts for or uses the local
password. Clearing App data or uninstalling the App removes the local snapshot;
files you explicitly exported remain in the location you chose. Automatic
saves never open a document picker, and the local snapshot is not
imported/restored automatically (restoring backups remains unsupported).

### Backup export

**Export Backup** explicitly opens the Android Storage Access Framework
document picker so you choose the destination file (suggested name
`esp32-keyboard-password-backup-YYYYMMDD-HHmmss.json`). The exported UTF-8 JSON
contains the exact 84-byte vault metadata blob and each valid record's encrypted
fields, Base64-encoded:

```json
{
  "format": "esp32_keyboard_password_backup",
  "version": 2,
  "exported_at": "<ISO-8601>",
  "device": "<BLE device name>",
  "vault_meta": "<base64 of raw 84-byte meta blob>",
  "records": [
    {
      "name": "<plaintext metadata name>",
      "nonce": "<base64>",
      "ciphertext": "<base64>",
      "tag": "<base64>",
      "raw_record": "<base64 of raw v3 record blob>"
    }
  ]
}
```
The backup file contains encrypted records and plaintext record names. It does
not contain plaintext passwords or the local password, and records carry no
numeric ID. An initialized vault with no records can still be exported
(metadata only, empty `records` list). Restoring/importing backups is not
supported.

### Firmware requirement

The Passwords tab requires backup-aware firmware exposing `0xE101`/`0xE102`
with the kind/name-list record protocol. Older firmware is detected only by
missing `E101`/`E102` characteristics or legacy record-shaped payloads
(`PR`/`PM`), which map to firmware unsupported. Because the old index
characteristic is never probed or used, detection is inherently limited: an
older empty vault or an older vault without the selected legacy record can
produce an empty name list and valid metadata, resembling an initialized empty
new-protocol vault. No data corruption or wrong-record display occurs, and no
backward compatibility or migration is provided. Managing the vault
(setup/add/edit/delete) additionally requires firmware exposing
`0xE104`/`0xE105` and handling the authenticated name-keyed management commands.
The Keyboard and Macros tabs continue to work normally either way.

### Security boundaries

The App does not derive or decrypt keys, does not read or reveal plaintext
passwords, and does not store local passwords or manual secrets. Transient
password fields are masked/cleared after send or cancel, and command/frame byte
arrays are zeroed after use. There is no input/typing-to-host action and no
keyboard Report Target switching in the App; on-device Input Password remains a
keyboard-only feature. No new permissions or external storage are added; only
the App-private local snapshot file is stored by the App.

## Troubleshooting: firmware upgrades and a stale Bluetooth GATT cache

After a firmware update that changes BLE GATT attributes — for example adding
the password/admin characteristics or changing characteristic handle ranges on
the `0x181C` service — Android may keep a stale cached GATT database for the
previously bonded keyboard. Syncing can then stall or fail even though the
keyboard firmware is healthy.

If sync stalls or fails with a timeout, a missing service/characteristic, or a
stale-GATT hint:

1. Forget/unpair the keyboard in Android Bluetooth settings.
2. Clear the keyboard bond on the keyboard (follow the firmware instructions).
3. Re-pair the keyboard in Android Bluetooth settings.
4. If pairing still fails, turn Bluetooth off and on (or restart the phone) and
   try again.
5. Scan, connect and retry sync.

The App now bounds each GATT connection, MTU, service-discovery, read, write,
offset, and update wait, and shows a forget/unpair + re-pair hint on timeout,
missing GATT attributes, or connection loss during sync instead of waiting
indefinitely on SYNCHING or silently returning to idle. A single sync attempt
also has an overall timeout. Re-pairing is the recovery for a stale cached GATT
database; the App does not modify firmware or clear Android's Bluetooth cache
automatically.

## Requirements

- Android device with Bluetooth LE support
- A compatible BLE keyboard firmware
- Backup-aware firmware for the Passwords tab; management-aware firmware for vault setup/add/edit/delete (optional)

## License

This program is free software: you can redistribute it and/or modify it under
the terms of the GNU General Public License as published by the Free Software
Foundation, either version 3 of the License, or (at your option) any later version.

See the [LICENSE](LICENSE) file for the full license text.
