// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** User-visible guidance shown when JSON import is blocked by the sync gate. */
const val IMPORT_REQUIRES_SYNC_MESSAGE = "请先同步键盘密码库后再导入 JSON"

/** Exact overwrite confirmation text required before replacing the local cache. */
const val IMPORT_OVERWRITE_CONFIRMATION_MESSAGE =
    "将使用导入的 JSON 文件内容替换当前的安全密码设置。"

/**
 * Pure helpers for the JSON import flow: bounded strict UTF-8 reading, strict
 * backup parsing, pending-preview state validation/invalidation and outcome
 * messages. Never decrypts backups, logs contents/names/secrets or touches BLE.
 */
sealed interface PasswordImportReadResult {
    data class Success(val json: String) : PasswordImportReadResult
    data class Failure(val message: String) : PasswordImportReadResult
}

sealed interface PasswordImportParseResult {
    data class Parsed(val backup: ParsedPasswordBackup) : PasswordImportParseResult
    data class Failure(val message: String) : PasswordImportParseResult
}

object PasswordImportFileReader {
    private const val BUFFER_SIZE = 8 * 1024

    /**
     * Reads at most [maxBytes] bytes from [input] while streaming, closes the
     * stream, rejects a UTF-8 BOM and decodes strictly (malformed UTF-8 fails).
     * Rejects oversized input before returning any text for parsing.
     */
    fun readUtf8(
        input: InputStream,
        maxBytes: Int = PasswordBackupJson.MAX_JSON_BYTES
    ): PasswordImportReadResult {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        try {
            input.use { stream ->
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > maxBytes) {
                        return PasswordImportReadResult.Failure(
                            "Backup file is too large: exceeds $maxBytes bytes (256 KiB limit)"
                        )
                    }
                    out.write(buffer, 0, read)
                }
            }
        } catch (e: IOException) {
            return PasswordImportReadResult.Failure(
                "Unable to read backup file: ${e.message ?: e.javaClass.simpleName}"
            )
        } catch (e: SecurityException) {
            return PasswordImportReadResult.Failure("Unable to read backup file: permission denied")
        }
        val bytes = out.toByteArray()
        if (bytes.size > maxBytes) {
            return PasswordImportReadResult.Failure(
                "Backup file is too large: exceeds $maxBytes bytes (256 KiB limit)"
            )
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return PasswordImportReadResult.Failure(
                "Backup file contains a UTF-8 BOM; save it as plain UTF-8 without BOM"
            )
        }
        val json = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: CharacterCodingException) {
            return PasswordImportReadResult.Failure("Backup file is not valid UTF-8")
        }
        return PasswordImportReadResult.Success(json)
    }

    /** Reads and parses a backup using the production strict parser. */
    fun readAndParse(
        input: InputStream,
        maxBytes: Int = PasswordBackupJson.MAX_JSON_BYTES
    ): PasswordImportParseResult {
        return when (val read = readUtf8(input, maxBytes)) {
            is PasswordImportReadResult.Failure ->
                PasswordImportParseResult.Failure(read.message)
            is PasswordImportReadResult.Success -> parseJson(read.json)
        }
    }

    fun parseJson(json: String): PasswordImportParseResult {
        return try {
            PasswordImportParseResult.Parsed(PasswordBackupParser.parse(json))
        } catch (e: PasswordBackupFormatException) {
            PasswordImportParseResult.Failure(
                "Invalid password backup: ${e.message ?: "format error"}"
            )
        }
    }
}

/**
 * Immutable pending preview. Captures the target address and the exact cache
 * state that was current when the file was previewed so confirmation cannot
 * apply the backup to a different cache or keyboard.
 */
data class PendingBackupImport(
    val address: String,
    val parsed: ParsedPasswordBackup,
    val expectedPrevious: ExpectedPreviousCache
) {
    val preview: PasswordBackupPreview
        get() = parsed.preview
}

sealed interface PasswordImportOutcome {
    val message: String

    data class Imported(val address: String, val entry: VaultCacheEntry) : PasswordImportOutcome {
        val localRevision: ULong get() = entry.localRevision
        override val message: String
            get() = PasswordImportFlow.successMessage(entry.localRevision)
    }

    data class Blocked(val reason: ImportGateReason) : PasswordImportOutcome {
        override val message: String
            get() = PasswordImportFlow.gateBlockedMessage(reason)
    }

    data class Rejected(val detail: String) : PasswordImportOutcome {
        override val message: String
            get() = "Backup cannot be imported: $detail"
    }

    data class Failed(override val message: String) : PasswordImportOutcome

    data object Cancelled : PasswordImportOutcome {
        override val message: String get() = "Backup import cancelled"
    }
}

object PasswordImportFlow {
    fun requiresSyncMessage(): String = IMPORT_REQUIRES_SYNC_MESSAGE

    fun overwriteConfirmationMessage(): String = IMPORT_OVERWRITE_CONFIRMATION_MESSAGE

    fun successMessage(localRevision: ULong): String = "本地版本已变为 $localRevision"

    fun gateBlockedMessage(reason: ImportGateReason): String {
        return when (reason) {
            ImportGateReason.ALLOWED -> "Import is available"
            ImportGateReason.DISCONNECTED -> "Connect to the keyboard before importing"
            ImportGateReason.NOT_SYNCED -> "Refresh the password vault before importing"
            ImportGateReason.BUSY -> "Password sync operation in progress"
            ImportGateReason.UNSUPPORTED_FIRMWARE ->
                "Firmware update required: vault revision is unsupported"
            ImportGateReason.KEYBOARD_NO_VAULT ->
                "The keyboard has no initialized password vault"
            ImportGateReason.CACHE_MISSING -> "No local cache for this keyboard"
            ImportGateReason.CACHE_CORRUPT -> "Local cache is unreadable"
            ImportGateReason.CACHE_LEGACY -> "Legacy local cache has no revision"
            ImportGateReason.CACHE_ADDRESS_MISMATCH ->
                "Local cache belongs to a different keyboard address"
            ImportGateReason.PENDING_LOCAL_CHANGES ->
                "Local changes are already pending sync"
            ImportGateReason.VERSION_MISMATCH ->
                "Local cache is older than the keyboard vault"
            ImportGateReason.CONFLICT -> "Local cache is newer than the keyboard vault"
        }
    }

    fun sourceRevisionText(preview: PasswordBackupPreview): String {
        return preview.sourceRevision?.toString() ?: "unknown"
    }

    /**
     * Creates a pending preview only when the production import precondition is
     * still satisfied and no export/management operation is in flight.
     */
    fun beginPending(
        snapshot: PasswordVaultSyncSnapshot,
        parsed: ParsedPasswordBackup,
        managementBusy: Boolean,
        exporting: Boolean
    ): PendingBackupImport? {
        if (managementBusy || exporting || snapshot.exporting) return null
        if (snapshot.loading || snapshot.busy) return null
        if (!snapshot.importGate.allowed) return null
        val address = VaultCacheAddress.normalize(snapshot.address) ?: return null
        if (snapshot.cache !is VaultCacheReadResult.Loaded) return null
        return PendingBackupImport(
            address = address,
            parsed = parsed,
            expectedPrevious = snapshot.cache.toExpectedPreviousCache()
        )
    }

    /** True only while the preview still matches the target and unchanged cache. */
    fun isConfirmable(
        pending: PendingBackupImport?,
        snapshot: PasswordVaultSyncSnapshot,
        currentAddress: String?,
        managementBusy: Boolean,
        exporting: Boolean
    ): Boolean {
        if (pending == null) return false
        if (managementBusy || exporting || snapshot.exporting) return false
        if (snapshot.loading || snapshot.busy) return false
        if (!snapshot.importGate.allowed) return false
        val address = VaultCacheAddress.normalize(currentAddress) ?: return false
        if (address != pending.address) return false
        if (snapshot.address != pending.address) return false
        return snapshot.cache.toExpectedPreviousCache() == pending.expectedPrevious
    }

    fun onTargetChanged(
        pending: PendingBackupImport?,
        newAddress: String?
    ): PendingBackupImport? {
        if (pending == null) return null
        return if (pending.address == VaultCacheAddress.normalize(newAddress)) pending else null
    }

    fun onDisconnected(pending: PendingBackupImport?): PendingBackupImport? = null

    fun onBusyChanged(pending: PendingBackupImport?, busy: Boolean): PendingBackupImport? {
        return if (busy) null else pending
    }

    fun onCacheChanged(
        pending: PendingBackupImport?,
        snapshot: PasswordVaultSyncSnapshot
    ): PendingBackupImport? {
        if (pending == null) return null
        if (snapshot.cache.toExpectedPreviousCache() != pending.expectedPrevious) return null
        return pending
    }
}
