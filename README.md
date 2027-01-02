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
- Passwords tab for listing/reading the encrypted vault, explicit v3 backup export/JSON backup import on a per-keyboard local sync cache with revision/pending state, restoring the keyboard from the local cache over BLE, and managing records by name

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
  Kind `3` reads the current vault revision: after selecting kind 3 at offset
  `0` with no name (`E102` frame `[3, 0, 0, 0]`), the App reads the 8-byte
  payload from `E101` using the same bounded select/read helpers, mutex,
  single-in-flight ownership and timeouts as backup reads, and decodes it as an
  unsigned 64-bit little-endian integer. This is only valid for an initialized
  vault (same preconditions as kinds 0/1); an uninitialized vault uses the
  no-vault path. Only genuine protocol-unsupported results require a firmware
  update: an app-level Unsupported response, an explicitly rejected kind-3
  select write with GATT status `0x06` (`REQUEST_NOT_SUPPORTED`), a
  missing/wrong-length payload, or a malformed/oversized bounded read. Timeouts
  and other BLE errors — including authentication/encryption/bonding failures
  (`0x05`/`0x85`/`0x86`), write-not-permitted (`0x03`), in-flight/start/drain
  failures and all other transport failures — are treated as transient
  not-synced/retryable errors, not as old firmware. The revision is never
  derived from `exported_at`, timestamps, file metadata or cached guesses.
- The name-list blob (kind 1) is a concatenation of `[name_len][name]` entries
  for every valid encrypted record in canonical ASCII-case-insensitive
  ascending order, with no count prefix and empty when there are no records;
  it is read from offset 0 to EOF. Record blobs (kind 2) are version 3 (`PR`,
  version 3, name length, plaintext name, 12-byte nonce, ciphertext, 16-byte
  tag) and contain no numeric record ID.
- Management characteristics: `0xE104` (`PASSWORD_ADMIN_COMMAND`, write-only,
  encrypted; one frame per write) and `0xE105` (`PASSWORD_ADMIN_RESULT`,
  read-only, encrypted; 8-byte result). Management is optional and independent
  of backup: firmware with only `0xE102`/`0xE101` still lists/reads records, but
  explicit v3 export requires kind 3 and a per-keyboard local cache, and
  management actions are disabled with an explanation. The App-private legacy
  v2 snapshot is only a legacy migration source, not an export path.

The page shows vault status (disconnected/scanning, loading, firmware unsupported,
uninitialized, empty, records, busy/lockout/error) and Refresh, Add Password,
Export Backup, Import backup (从 JSON 导入), plus per-record View details, Edit and Delete. Each record is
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

### Per-keyboard local sync cache and pending state

The App keeps one local sync cache entry per normalized BLE address (the
uppercase MAC address of the sync target) inside the App-private `vault-cache`
directory. No file picker or storage permission is involved. Both `vault-backup`
(legacy) and `vault-cache` are excluded from Android Auto Backup, cloud backup
and device transfer, and are never written to public storage. Each entry is
stored as one JSON document replaced atomically via a same-directory temp file,
flush/fsync and rename; updates are serialized, persist across app restarts, and
entries for different addresses never mix.

Each entry stores the normalized address, the local revision `A` (unsigned
64-bit decimal string, no signed overflow), `local_change_pending`, device name,
timestamp, the exact 84-byte vault metadata and the raw encrypted record blobs
(plus plaintext record names like a backup). It never contains plaintext
passwords or the local unlock password, and payloads, names and secrets are
never logged. Missing, legacy-format or corrupt entries are handled without
crashing; a corrupt entry is reported as unreadable and is not overwritten
automatically.

`local_change_pending` rules:

- Set to `true` by JSON import or local edits. The pure `importBackupToCache`
  helper and production JSON import flow only apply when a local cache already
  exists for the address, replace metadata and all records atomically, set
  `A = A_old + 1` (never the JSON revision + 1), and set pending to `true`.
  Legacy v2 imports are allowed with an unknown source revision (`null`) and a
  warning. Import never writes to the keyboard or SAF, never touches the legacy
  snapshot and never decrypts records.
- Cleared by a successful keyboard download/replacement (`A = K`,
  `pending = false`), by explicit keyboard-version adoption in a conflict, or
  after the keyboard accepts the local cache (`markAcceptedByKeyboard(address,
  revision = A)` sets `pending = false` and leaves `A` unchanged).
- Explicit v3 export never bumps `A` and never clears pending.

### Legacy v2 single snapshot

The previous App-private `vault-backup/latest.json` envelope (v2 payload) is
treated as a legacy snapshot. It is detected read-only and presented with its
unknown revision, record count, export timestamp and device name; it is never
automatically assigned to any keyboard address. Migration to an address cache
requires both explicit user confirmation for the current target keyboard and a
successful synchronized keyboard read: the cache is created from that confirmed
keyboard state (`A = K`, `pending = false`) and the legacy snapshot is retired
(deleted). Cancel leaves the legacy snapshot untouched and no cache entry is
created. Revision-capable firmware never writes a v2 legacy snapshot. Firmware
without revision support may keep the old v2 snapshot behavior only when no
per-keyboard v3 cache is active; transient BLE/revision errors do not qualify
as revision-unsupported firmware and never trigger legacy v2 snapshot writes.
The App-private legacy snapshot is not an explicit export path.

### Sync direction matrix and import gate

The App never pushes local changes to the keyboard automatically and never
silently overwrites either side. Revisions are compared as unsigned 64-bit
values only:

- **Revision unsupported / older firmware**: show firmware update required; do
  not sync or overwrite any per-address cache; import gate is false. The
  password list/read UI still works, and an existing cache is preserved, but
  sync cache updates and v3 export are unavailable. Unsupported state is never
  exported as a current revision.
- **Keyboard vault absent (`Uninitialized`, `K = 0`)**: with no local cache there
  is no cache state; with a local cache the UI prompts to restore the local
  cache to the keyboard. Nothing is written automatically and the cache stays
  unchanged; the import gate is false.
- **No local cache for the address + keyboard has vault at `K`**: with no legacy
  snapshot, download the keyboard vault and initialize the cache with `A = K`,
  `pending = false`. If an unconfirmed legacy snapshot exists, require explicit
  target-keyboard confirmation first; after confirmation plus a successful sync,
  initialize `A = K`, `pending = false` and retire the legacy snapshot.
- **`K > A`**: download the keyboard vault, replace the local cache with `A = K`,
  `pending = false`. A pending lower local revision is never pushed.
- **`K == A`, `pending = false`**: clean synced / no-op; reuse the cache. The
  import gate is true when connected, synced read succeeded, revision is
  supported and the App is not loading/busy.
- **`K == A`, `pending = true`**: equal-revision pending conflict. Do not
  overwrite or restore automatically; the import gate is false. Only explicit
  keyboard-version adoption clears pending (replacing the cache with the
  keyboard copy and `pending = false`); equal revisions cannot be pushed
  because local restore requires `A > K`.
- **`K < A`**: local-newer conflict. Never overwrite local or silently push;
  the import gate is false. Explicit choices: (1) **Use keyboard version**
  replaces the local cache with the keyboard copy (`A = K`, `pending = false`);
  (2) **Restore keyboard from local cache** is allowed only when `A > K` (or
  when the keyboard has no vault) with explicit user confirmation and a
  supported E104/E105 restore port. The restore button is enabled only when the
  BLE keyboard is connected and exposes the admin/restore characteristics; it
  keeps an unavailable explanation otherwise. Nothing is written until the
  confirmation dialog's confirm action is pressed. After the keyboard accepts
  the restore (COMMIT OK), the App clears pending for `A` without changing `A`.
- **Initialized legacy keyboard with `K = 0`**: behaves as `K < A` when `A > 0`
  (local-newer conflict).
- **Legacy cache without revision**: fetch the keyboard and require an explicit
  choice; it is never auto-overwritten or auto-assigned.
- **Corrupt cache**: report unreadable; explicit keyboard-version choice is
  required to replace it.

The pure `ImportGate` exposes whether a downstream import UI may proceed. It is
true only when connected, the vault read succeeded, revision is supported, a
valid cache exists for the current address (its stored address must match the
current target), `A == K`, no local change is pending, there is no unresolved
conflict, and the App is not loading/busy. Every other state returns false with
a reason (disconnected, not synced, unsupported firmware, pending, cache
missing, cache address mismatch, version mismatch, conflict, keyboard no
vault, legacy/corrupt cache, busy). The production import path enforces this
gate and refuses to mutate the cache when blocked.

### Backup export

**Export Backup** explicitly opens the Android Storage Access Framework
document picker only after the user taps the button (suggested name
`esp32-keyboard-password-backup-YYYYMMDD-HHmmss.json`). It exports the active
per-address local cache as schema **v3**, with `vault_revision` equal to the
cache's local revision `A`. Export works offline when a valid cache exists,
including while local changes are pending; it does not increment `A`, does not
clear pending and does not modify the cache. Export is unavailable with a clear
message when no cache exists for the current address, the cache is unreadable,
or the keyboard firmware's vault revision is unsupported. A legacy snapshot is
never exported as the current revision; the App-private legacy v2 snapshot is
not an explicit export path. Listing/reading still works on firmware without
kind 3, but explicit v3 export requires kind-3 revision support and a local
cache. The exported UTF-8 JSON contains the
exact 84-byte vault metadata blob and each valid record's encrypted fields,
Base64-encoded:

```json
{
  "format": "esp32_keyboard_password_backup",
  "version": 3,
  "vault_revision": 42,
  "exported_at": "<ISO-8601, display only>",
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

`version` is the document schema version and `vault_revision` is an independent
unsigned 64-bit revision (`0` through `18446744073709551615`). `exported_at` is
display metadata only and is never used as a revision. The backup file contains
encrypted records and plaintext record names; it does not contain plaintext
passwords or the local password, and records carry no numeric ID. An initialized
vault with no records can still be exported (metadata only, empty `records`
list).

The strict `PasswordBackupParser` for import/preview accepts v3 (with required
numeric `vault_revision`) and legacy v2 (exact v2 fields, no `vault_revision`;
a v2 document containing `vault_revision` is rejected). It rejects unknown or
missing `format`, versions other than 2/3, malformed/truncated JSON, duplicate
or unexpected keys, wrong types, invalid Base64, metadata not exactly 84 bytes,
more than 255 records, documents over 256 KiB, invalid record names (trimmed
1–15 printable ASCII, not reserved `meta`, no spaces-only names),
`raw_record` outside 41–111 bytes, and nonce/ciphertext/tag inconsistent with
`raw_record`, as well as trailing data. Metadata and raw record bytes are
preserved byte-for-byte without decrypting or re-encrypting. It returns preview
data (record count, `exported_at`, device, source revision — `null` for v2 —
warnings and legacy flag) and never plaintext passwords.

### JSON import flow (local cache only)

**Import backup (从 JSON 导入)** is enabled only when the production
`ImportGate` allows import (connected, synced vault read succeeded, kind-3
revision supported, valid cache for the current address, `A == K`, no pending
local changes and no conflict) and no management/export/sync operation is in
flight (`managementState.busy`, exporting state, `vaultSyncState.busy` or
`loading`). `managementState.requiresRefresh` (an unknown/cancelled management
outcome) also blocks import and confirmation with the refresh-first guidance
“Refresh the password vault before retrying” until a successful Refresh clears
it. When disabled, the page shows **“请先同步键盘密码库后再导入 JSON”**
near the entry (plus the refresh-first message when management refresh is
required); a stale click that still reaches the ViewModel reports the same
guidance and does not launch a picker.

The entry opens the Android Storage Access Framework `OpenDocument` picker with
MIME type `application/json`; no legacy storage permission is requested. The
selected URI is read only for that file on an IO dispatcher with a hard
**256 KiB** streaming byte cap (checked while reading, before parsing, stream
closed on every path). Text must be strict UTF-8 without a BOM; malformed bytes
or a BOM are rejected with a clear error. The document is parsed by the strict
`PasswordBackupParser`; read/size/UTF-8/parse errors show a clear message
(including size/format/version/name/record reason where available), keep the
current cache untouched and never offer confirmation. No BLE/restore/export path
is called during read or import.

On a successful parse the App holds an immutable pending preview (captured
target address and expected previous cache) and shows a preview/confirmation
dialog containing record count, `exported_at`, JSON source revision (`unknown`
for legacy v2), device name and warnings (including the legacy v2 warning). The
preview contains no plaintext passwords and does not display raw blobs or record
names. The dialog shows the exact overwrite warning
**“将使用导入的 JSON 文件内容替换当前的安全密码设置。”** with **“取消”** and
**“确认”** actions. Cancel clears the preview and leaves cache/state untouched.
The preview is proactively cleared on target/address change, disconnect,
busy/loading/export changes, management busy/`requiresRefresh`, cache/gate
changes and refresh-required state through the pure flow helpers (not merely
revalidated at confirm). Confirmation revalidates the target, `ImportGate`,
management busy/`requiresRefresh`, export state and the exact expected previous
cache inside the serialized sync mutex. A blocked confirmation reports the
specific reason (gate reason, management busy, export busy, refresh required,
target changed or cache changed) rather than a generic cache-changed message.

Confirming calls the production import path: the entire cache entry is replaced
with the backup's raw meta/records byte-for-byte, `A = A_old + 1` (ignoring the
JSON `vault_revision`), `local_change_pending = true`, and a new `savedAt`
timestamp. Legacy v2 imports the same way with unknown source revision and a
warning; the legacy v2 snapshot is not deleted. On success the dialog dismisses,
the password list and vault status reflect the imported local cache/pending
state without connecting to the keyboard or writing to it, and the App reports
**“本地版本已变为 N”** using the actual saved local revision. Cache-write
failures leave the previous cache and pending flag unchanged. Import never
increments again, never auto-writes the keyboard and never schedules the legacy
snapshot backup path.

### Restore keyboard from local cache (BLE restore protocol)

Restore is available only from an explicit conflict (`A > K`) or the
no-keyboard-vault prompt (`A > 0` / no vault); `A == K` (including equal-pending)
and `A < K` are rejected, and keyboard-newer sync never overwrites the keyboard.
The no-vault prompt also requires local revision `A > 0`: revision `0` is never
offered, is rejected by the resolver and is rejected by the restore client before
any BLE write (firmware requires requested `A > current`). The restore port is
considered available only when the BLE keyboard is connected and exposes both
`0xE104`/`0xE105`; `restorePortAvailable` is kept in sync with
connection/admin-support state. `managementState.requiresRefresh` blocks both
import and restore (and disables their controls) until a successful Refresh.
Tapping restore shows a confirmation dialog warning that the device vault is
replaced and the next unlock uses the backup's local password, and displays the
device name, current keyboard revision (or no vault) and local/backup revision
with the requirement that local `A` be newer. **“取消”** leaves cache/keyboard
untouched; no BLE write occurs before **“确认”**. Confirm revalidates address,
cache entry, resolver decision, connected/admin support, busy/export/management
state, `managementState.requiresRefresh` and restore refresh gating inside the
serialized sync mutex, sets sync busy for the whole operation, and runs one
restore client operation under the shared password mutex/cancel token/GATT
ownership. Pending restore confirmations are proactively invalidated by the
same pure guard helpers on target change, disconnect, busy/loading/export,
management busy/`requiresRefresh`, cache/decision changes, restore-port flips
or refresh-required transitions.

The App uses the existing encrypted `0xE104` write command and `0xE105` 8-byte
result characteristics (never E101/E102 for restore, no new UUIDs). All frames
start with version `1`, use little-endian multi-byte fields and respect the
168-byte frame / MTU limit (`PasswordAdminMtu.canWrite`). Revision fields are
the **local cache revision A** (never the JSON source revision):

- `5 RESTORE_BEGIN` (12 bytes): `[1,5,count_lo,count_hi,revision(8 LE)]`
  (`count` 0..255); OK value `0`. The App rejects `A <= keyboardRevision` (if
  known) and `A == UINT64_MAX` before any BLE write.
- `6 RESTORE_META` (86 bytes): `[1,6,meta_blob(84)]`; OK value `0`.
- `7 RESTORE_RECORD` (5 + blob bytes, max 116): `[1,7,slot_lo,slot_hi,blob_len,blob...]`
  for slots `0..count-1`; raw v3 record blobs 41..111 bytes are sent verbatim
  (no decrypt/re-encrypt); OK value = new next expected index (`slot + 1`).
- `8 RESTORE_COMMIT` (10 bytes): `[1,8,revision(8 LE)]`; OK value `count`;
  atomically switches the keyboard vault and revision to `A`.
- `9 RESTORE_ABORT` (2 bytes): `[1,9]`; always clears keyboard staging; value
  `0`.

Result frames are exactly 8 bytes: `[version=1, opcode_echo, status, 0,
value_lo, value_hi, 0, 0]`. Status mapping: `0=OK`, `1=INVALID_ARG`, `5=FULL`,
`8=BUSY`, `9=INTERNAL`, `12=REVISION_STALE`, `13=REVISION_REQUIRED`,
`14=RESTORE_NOT_ACTIVE`, `15=RESTORE_SEQUENCE`, `16=RESTORE_INCOMPLETE`.
Unknown statuses, wrong length/version/opcode, nonzero reserved bytes or an
unexpected `value` are protocol failures, never success.

The client executes strictly BEGIN → META → RECORD(0..count-1) → COMMIT with one
write + one result read per step and no automatic retries. Any transport
exception, malformed result, non-OK status or cancellation stops immediately
without sending COMMIT and makes a best-effort `RESTORE_ABORT` only after a
command write has reached or may have reached the wire; pre-validation and
pre-wire `Unsupported`/`Disconnected`/`MtuTooSmall` failures do not send ABORT.
The ABORT frame is followed by reading and parsing/ignoring its 8-byte result
under `NonCancellable`; abort write/read/parse failures never mask the original
error, and coroutine cancellation attempts ABORT before rethrowing. Temporary
frame and result buffers are zeroed and frames/blobs/names/secrets are never
logged. Only COMMIT OK updates the local cache via
`markAcceptedByKeyboard(address, A)` (clears pending, keeps `A`), attempts a
best-effort password-list refresh from the keyboard, and reports the restored
and prior versions; if that refresh fails the commit is still reported with a
refresh warning. Known device-status failures leave the keyboard vault,
local cache and pending state unchanged (the keyboard rejected before commit)
and show the specific status guidance. Unknown outcomes (timeout, transport or
malformed-result read/write failure, unexpected result value, or cancellation
after starting) show a distinct outcome-unknown notice saying the keyboard may
have committed or kept its old vault and that local cache/pending are unchanged.
Those outcomes also set a persistent `restoreRequiresRefresh` gate: the restore
button and confirmation validation stay blocked, retries do not send BEGIN, and
“Refresh the password vault before retrying” is shown until a successful
Refresh/vault reload clears it (address change resets it; successful fresh sync
reloads and clears it). `REVISION_STALE` triggers a refresh/sync and tells the
user the keyboard is newer or equal; other known statuses show clear messages.
Restore is never triggered automatically during sync.

### Current limitations

- This release is verified by JVM unit tests and compile checks only: no
  device/emulator, Robolectric, runtime BLE, SAF picker interaction or Compose
  UI verification was run. JSON import and BLE restore were validated with
  pure/JVM tests and compile checks only.
- Kind-3 revision support and the encrypted restore protocol follow the
  keyboard firmware protocol (esp32_keyboard issues/PRs #100/#102). Real-device
  revision reads, SAF file picking and BLE restore writes remain untested here.
- Manual device validation checklist (not performed in this environment):
  1. Build/install on a real Android device with a restore-protocol keyboard.
  2. Connect and sync so the Passwords page shows the import entry enabled;
     disconnect or create a conflict and confirm the button disables with
     “请先同步键盘密码库后再导入 JSON”.
  3. Pick a valid v3 JSON and a legacy v2 JSON with SAF; verify preview fields,
     exact overwrite text, cancel/confirm behavior and “本地版本已变为 N”.
  4. Verify oversize (>256 KiB), bad UTF-8/BOM and malformed/unknown-version
     files show errors and leave the cache unchanged.
  5. Import a backup and verify the cache shows pending/local revision N+1 and
     the keyboard is still at its prior revision.
  6. Trigger Restore keyboard from local cache, verify the confirmation warning
     and revisions, confirm, and verify the keyboard unlocks with the backup's
     local password and pending clears at the same local revision.
  7. Exercise disconnect/timeout during restore and confirm the old keyboard
     vault is intact, local pending remains, restore stays blocked, and a
     successful Refresh is required before retry.
  8. Trigger an unknown management outcome and confirm both import and restore
     show refresh-first gating until Refresh succeeds; then test A==0 no-vault
     cache is not offered for restore.

### Firmware requirement

The Passwords tab requires backup-aware firmware exposing `0xE101`/`0xE102`
with the kind/name-list record protocol (kinds 0, 1 and 2); backup-only
firmware can still list/read the vault. Per-keyboard sync cache comparisons, the
import gate and explicit v3 export additionally require kind 3 to return the
8-byte unsigned little-endian vault revision. If kind 3 is genuinely
protocol-unsupported (app-level Unsupported, rejected kind-3 select with GATT
`0x06`, missing/wrong-length payload, malformed/oversized bounded read), the UI
shows a firmware-update-required message and disables cache sync/import/export
while keeping the existing password list/read UI and any existing local cache
intact. Timeouts, authentication/encryption/permission failures
(`0x05`/`0x85`/`0x86`), write-not-permitted (`0x03`) and other BLE transport
errors are shown as not synced/retryable instead; they never trigger the
old-firmware legacy v2 snapshot fallback. The revision is never inferred from
timestamps or file metadata. Older firmware
is detected only by missing `E101`/`E102` characteristics or legacy
record-shaped payloads (`PR`/`PM`), which map to firmware unsupported. Because
the old index characteristic is never probed or used, detection is inherently
limited: an older empty vault or an older vault without the selected legacy
record can produce an empty name list and valid metadata, resembling an
initialized empty new-protocol vault. No data corruption or wrong-record
display occurs, and no backward compatibility or migration is provided.
Managing the vault (setup/add/edit/delete) additionally requires firmware
exposing `0xE104`/`0xE105` and handling the authenticated name-keyed management
commands; restoring the keyboard from the local cache requires the same
`0xE104`/`0xE105` characteristics with restore opcodes `5..9` and the 8-byte
result format above. JSON import itself is local-cache only and requires the
import gate (synced `A == K` with kind-3 revision support). The Keyboard and
Macros tabs continue to work normally either way.

### Security boundaries

The App does not derive or decrypt keys, does not read or reveal plaintext
passwords, and does not store local passwords or manual secrets. Transient
password fields are masked/cleared after send or cancel, and command/restore
frame byte arrays are zeroed after use. JSON import reads only the selected SAF
document with a 256 KiB cap and strict UTF-8, and never decrypts or logs backup
contents, record names or secrets. Cache payloads, record names and secrets are
never logged; failure status reports only error classes. There is no
input/typing-to-host action and no keyboard Report Target switching in the App;
on-device Input Password remains a keyboard-only feature. No new permissions or
external storage are added; only App-private per-address cache entries and the
legacy snapshot file are stored by the App.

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
- Backup-aware firmware for the Passwords tab; kind-3 revision firmware for sync cache/import gate/v3 export; management/restore-aware firmware (`0xE104`/`0xE105`, restore opcodes 5..9) for vault setup/add/edit/delete and keyboard restore (optional)

## License

This program is free software: you can redistribute it and/or modify it under
the terms of the GNU General Public License as published by the Free Software
Foundation, either version 3 of the License, or (at your option) any later version.

See the [LICENSE](LICENSE) file for the full license text.
