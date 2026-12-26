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
- Passwords tab for viewing encrypted vault metadata and backing up the encrypted vault

## Passwords tab and encrypted vault backup

The Passwords tab is read-only. It reads the keyboard's encrypted password vault
through the optional BLE characteristics `0xE103` (13-byte index bitmask),
`0xE102` (4-byte select/seek) and `0xE101` (chunked backup data) on the `0x181C`
service, then shows:

- vault status (not initialized, empty, number of records, or firmware unsupported);
- each valid record as `ID xx`, its plaintext metadata name, and encrypted record size;
- a Refresh action and an Export backup action.

The app never displays or asks for the local password, never displays or decrypts
plaintext passwords, and never modifies the vault. Records with malformed or
unsupported blobs are skipped and counted in the status.

### Backup export

**Export backup** opens the Android Storage Access Framework document picker so
you choose the destination file (suggested name
`esp32-keyboard-password-backup-YYYYMMDD-HHmmss.json`). The exported UTF-8 JSON
contains the exact 84-byte vault metadata blob and each valid record's encrypted
fields, Base64-encoded:

```json
{
  "format": "esp32_keyboard_password_backup",
  "version": 1,
  "exported_at": "<ISO-8601>",
  "device": "<BLE device name>",
  "vault_meta": "<base64 of raw 84-byte meta blob>",
  "records": [
    {
      "id": 1,
      "name": "<plaintext metadata name>",
      "nonce": "<base64>",
      "ciphertext": "<base64>",
      "tag": "<base64>",
      "raw_record": "<base64 of raw record blob>"
    }
  ]
}
```

The backup file contains encrypted records and plaintext record names. It does
not contain plaintext passwords or the local password. An initialized vault with
no records can still be exported (metadata only, empty `records` list).
Restoring/importing backups is not supported yet.

### Firmware requirement

The Passwords tab requires backup-aware keyboard firmware that exposes the
`0xE101`–`0xE103` characteristics. On older firmware the page shows that firmware
does not support password backup, while the Keyboard and Macros tabs continue to
work normally.

## Requirements

- Android device with Bluetooth LE support
- A compatible BLE keyboard firmware
- Backup-aware firmware on the keyboard for the Passwords tab (optional)

## License

This program is free software: you can redistribute it and/or modify it under
the terms of the GNU General Public License as published by the Free Software
Foundation, either version 3 of the License, or (at your option) any later version.

See the [LICENSE](LICENSE) file for the full license text.
