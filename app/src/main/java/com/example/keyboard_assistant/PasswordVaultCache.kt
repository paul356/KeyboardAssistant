// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import java.io.File
import java.io.IOException
import java.util.Locale

class VaultCacheLegacyException(message: String) : Exception(message)

/** Normalized BLE address used as the per-keyboard cache identity. */
object VaultCacheAddress {
    private val MAC_REGEX = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

    fun normalize(address: String?): String? {
        val trimmed = address?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val upper = trimmed.uppercase(Locale.ROOT)
        return upper.takeIf { MAC_REGEX.matches(it) }
    }

    fun fileName(address: String): String {
        val normalized = normalize(address) ?: throw IllegalArgumentException("Invalid BLE address")
        return normalized.replace(':', '-') + ".json"
    }
}

/**
 * Per-address local sync cache entry. Contains encrypted metadata/records and
 * their plaintext names, device name, timestamps, local revision A and the
 * pending flag. Never contains plaintext passwords or a local password.
 */
data class VaultCacheEntry(
    val schemaVersion: Int,
    val address: String,
    val localRevision: ULong,
    val localChangePending: Boolean,
    val deviceName: String,
    val savedAt: String,
    val meta: VaultMeta,
    val records: List<VaultRecord>
) {
    companion object {
        const val SCHEMA_VERSION = 1
    }
}

sealed interface VaultCacheReadResult {
    data object Missing : VaultCacheReadResult
    data class Loaded(val entry: VaultCacheEntry) : VaultCacheReadResult
    data class Legacy(val message: String) : VaultCacheReadResult
    data class Corrupt(val reason: String) : VaultCacheReadResult
}

sealed interface ImportBackupToCacheResult {
    data class Applied(val entry: VaultCacheEntry) : ImportBackupToCacheResult
    data object NoLocalCache : ImportBackupToCacheResult
    data class Rejected(val reason: String) : ImportBackupToCacheResult
}

sealed interface VaultCacheUpdateResult {
    data class Updated(val entry: VaultCacheEntry) : VaultCacheUpdateResult
    data class Rejected(val reason: String) : VaultCacheUpdateResult
}

/**
 * Pure import helper for JSON backup import (downstream UI): only allowed when
 * a local cache already exists for the address (no unsynced fallback). It
 * replaces metadata and all records with the parsed raw blobs, advances
 * A = A_old + 1 (never the JSON revision + 1), sets pending=true, and never
 * touches the keyboard or SAF. Legacy v2 backups (sourceRevision=null) are
 * accepted.
 */
fun importBackupToCache(
    current: VaultCacheEntry?,
    backup: ParsedPasswordBackup,
    savedAt: String
): ImportBackupToCacheResult {
    if (current == null) return ImportBackupToCacheResult.NoLocalCache
    if (current.localRevision == ULong.MAX_VALUE) {
        return ImportBackupToCacheResult.Rejected("Local revision cannot be incremented")
    }
    val entry = current.copy(
        localRevision = current.localRevision + 1UL,
        localChangePending = true,
        deviceName = backup.deviceName,
        savedAt = savedAt,
        meta = backup.meta,
        records = backup.records
    )
    return ImportBackupToCacheResult.Applied(entry)
}

fun createCacheEntryFromKeyboard(
    address: String,
    revision: ULong,
    deviceName: String,
    savedAt: String,
    meta: VaultMeta,
    records: List<VaultRecord>
): VaultCacheEntry {
    val normalized = VaultCacheAddress.normalize(address)
        ?: throw IllegalArgumentException("Invalid BLE address")
    PasswordBackupJson.validatePayloadInputs(meta, records)
    return VaultCacheEntry(
        schemaVersion = VaultCacheEntry.SCHEMA_VERSION,
        address = normalized,
        localRevision = revision,
        localChangePending = false,
        deviceName = deviceName,
        savedAt = savedAt,
        meta = meta,
        records = records
    )
}

fun markLocalChangePending(current: VaultCacheEntry): VaultCacheEntry {
    return current.copy(localChangePending = true)
}

fun markAcceptedByKeyboard(
    current: VaultCacheEntry,
    revision: ULong
): VaultCacheUpdateResult {
    if (revision != current.localRevision) {
        return VaultCacheUpdateResult.Rejected("Accepted revision does not match local cache")
    }
    return VaultCacheUpdateResult.Updated(current.copy(localChangePending = false))
}

/** Legacy PR #10 single snapshot preview (unknown revision, never auto-assigned). */
data class LegacySnapshotPreview(
    val recordCount: Int,
    val exportedAt: String,
    val deviceName: String,
    val savedAt: String,
    val sourceRevision: ULong? = null
) {
    val isLegacy: Boolean
        get() = true
}

sealed interface LegacySnapshotReadResult {
    data object Missing : LegacySnapshotReadResult
    data class Present(
        val preview: LegacySnapshotPreview,
        val backup: LocalVaultBackup
    ) : LegacySnapshotReadResult
    data class Corrupt(val message: String) : LegacySnapshotReadResult
}

object LegacyVaultSnapshotReader {
    fun read(store: LocalBackupStore): LegacySnapshotReadResult {
        return when (val read = store.read()) {
            LocalBackupReadResult.Missing -> LegacySnapshotReadResult.Missing
            is LocalBackupReadResult.Corrupt ->
                LegacySnapshotReadResult.Corrupt("Legacy snapshot is invalid")
            is LocalBackupReadResult.Loaded -> {
                try {
                    val parsed = PasswordBackupParser.parse(read.backup.payload)
                    if (!parsed.isLegacy || parsed.sourceRevision != null) {
                        LegacySnapshotReadResult.Corrupt("Legacy snapshot is not v2")
                    } else {
                        LegacySnapshotReadResult.Present(
                            preview = LegacySnapshotPreview(
                                recordCount = parsed.recordCount,
                                exportedAt = parsed.exportedAt,
                                deviceName = read.backup.deviceName,
                                savedAt = read.backup.savedAt
                            ),
                            backup = read.backup
                        )
                    }
                } catch (e: PasswordBackupFormatException) {
                    LegacySnapshotReadResult.Corrupt("Legacy snapshot is invalid")
                }
            }
        }
    }
}

/** Strict JSON envelope for one per-address cache entry. */
object VaultCacheEnvelopeJson {
    private val TOP_KEYS = setOf(
        "cache_schema", "address", "local_revision", "local_change_pending",
        "saved_at", "device", "vault_meta", "records"
    )
    private val RECORD_KEYS = setOf("name", "raw_record")

    fun encode(entry: VaultCacheEntry): String {
        require(entry.schemaVersion == VaultCacheEntry.SCHEMA_VERSION) {
            "Unsupported vault cache schema"
        }
        PasswordBackupJson.validatePayloadInputs(entry.meta, entry.records)
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"cache_schema\": ").append(entry.schemaVersion).append(",\n")
        builder.append("  \"address\": \"")
            .append(PasswordBackupJson.escape(entry.address))
            .append("\",\n")
        builder.append("  \"local_revision\": \"")
            .append(VaultRevisionCodec.encodeDecimal(entry.localRevision))
            .append("\",\n")
        builder.append("  \"local_change_pending\": ")
            .append(entry.localChangePending)
            .append(",\n")
        builder.append("  \"saved_at\": \"")
            .append(PasswordBackupJson.escape(entry.savedAt))
            .append("\",\n")
        builder.append("  \"device\": \"")
            .append(PasswordBackupJson.escape(entry.deviceName))
            .append("\",\n")
        builder.append("  \"vault_meta\": \"")
            .append(StrictBase64.encode(entry.meta.raw))
            .append("\",\n")
        if (entry.records.isEmpty()) {
            builder.append("  \"records\": []\n")
        } else {
            builder.append("  \"records\": [\n")
            entry.records.forEachIndexed { index, record ->
                builder.append("    {\n")
                builder.append("      \"name\": \"")
                    .append(PasswordBackupJson.escape(record.name))
                    .append("\",\n")
                builder.append("      \"raw_record\": \"")
                    .append(StrictBase64.encode(record.rawRecord))
                    .append("\"\n")
                builder.append("    }")
                if (index != entry.records.lastIndex) builder.append(",")
                builder.append("\n")
            }
            builder.append("  ]\n")
        }
        builder.append("}\n")
        val text = builder.toString()
        if (text.toByteArray(Charsets.UTF_8).size > PasswordBackupJson.MAX_JSON_BYTES) {
            throw IllegalArgumentException("Cache entry exceeds size limit")
        }
        return text
    }

    /**
     * @throws VaultCacheLegacyException when the document looks like an older
     * cache without the current schema/revision fields.
     * @throws LocalBackupFormatException for malformed/tampered input.
     */
    fun decode(json: String, expectedAddress: String): VaultCacheEntry {
        if (json.length > PasswordBackupJson.MAX_JSON_BYTES ||
            json.toByteArray(Charsets.UTF_8).size > PasswordBackupJson.MAX_JSON_BYTES
        ) {
            invalid()
        }
        val root = try {
            BackupJsonParser(json, "Invalid vault cache entry").parse()
        } catch (e: LocalBackupFormatException) {
            invalid()
        }
        val obj = root as? BackupJsonValue.JsonObject ?: invalid()
        val schemaValue = obj.fields["cache_schema"]
        if (schemaValue != null) {
            val schemaRaw = (schemaValue as? BackupJsonValue.JsonNumber)?.raw ?: invalid()
            if (schemaRaw != VaultCacheEntry.SCHEMA_VERSION.toString()) {
                throw VaultCacheLegacyException("Unsupported cache schema")
            }
        } else {
            invalid()
        }
        if (!obj.fields.containsKey("local_revision")) {
            throw VaultCacheLegacyException("Cache has no revision")
        }
        if (obj.fields.keys != TOP_KEYS) invalid()

        val addressRaw = obj.string("address")
        val address = VaultCacheAddress.normalize(addressRaw) ?: invalid()
        if (address != addressRaw) invalid()
        if (address != VaultCacheAddress.normalize(expectedAddress)) invalid()
        val revisionRaw = obj.string("local_revision")
        val revision = VaultRevisionCodec.parseDecimal(revisionRaw) ?: invalid()
        val pending = (obj.fields["local_change_pending"] as? BackupJsonValue.JsonBoolean)?.value
            ?: invalid()
        val savedAt = obj.string("saved_at")
        if (savedAt.isBlank()) invalid()
        val deviceName = obj.string("device")
        val metaBytes = decodeBase64(obj.string("vault_meta"))
        if (metaBytes.size != PasswordVaultLimits.META_LENGTH) invalid()
        val meta = try {
            VaultMetaParser.parse(metaBytes)
        } catch (e: VaultFormatException) {
            invalid()
        }
        val recordsValue = obj.fields["records"] as? BackupJsonValue.JsonArray ?: invalid()
        if (recordsValue.items.size > PasswordBackupJson.MAX_RECORDS) invalid()
        val records = ArrayList<VaultRecord>(recordsValue.items.size)
        for (item in recordsValue.items) {
            val recordObj = item as? BackupJsonValue.JsonObject ?: invalid()
            if (recordObj.fields.keys != RECORD_KEYS) invalid()
            val name = recordObj.string("name")
            if (PasswordNameRules.trimAsciiSpaces(name) != name) invalid()
            if (PasswordNameRules.validate(name) !is PasswordNameValidation.Valid) invalid()
            val raw = decodeBase64(recordObj.string("raw_record"))
            if (raw.size !in PasswordVaultLimits.RECORD_MIN_LENGTH..
                PasswordVaultLimits.RECORD_MAX_LENGTH
            ) {
                invalid()
            }
            val parsed = try {
                VaultRecordParser.parse(raw)
            } catch (e: VaultFormatException) {
                invalid()
            }
            if (parsed.name != name) invalid()
            records.add(parsed)
        }
        return VaultCacheEntry(
            schemaVersion = VaultCacheEntry.SCHEMA_VERSION,
            address = address,
            localRevision = revision,
            localChangePending = pending,
            deviceName = deviceName,
            savedAt = savedAt,
            meta = meta,
            records = records
        )
    }

    private fun BackupJsonValue.JsonObject.string(key: String): String {
        return (fields[key] as? BackupJsonValue.JsonString)?.value ?: invalid()
    }

    private fun decodeBase64(text: String): ByteArray {
        return try {
            StrictBase64.decode(text)
        } catch (e: PasswordBackupFormatException) {
            invalid()
        }
    }

    private fun invalid(): Nothing =
        throw LocalBackupFormatException("Invalid vault cache entry")
}

interface VaultCacheStore {
    fun read(address: String): VaultCacheReadResult
    fun write(entry: VaultCacheEntry)
    fun delete(address: String): Boolean
    fun listAddresses(): List<String>
}

/**
 * App-private per-address cache store under `<filesDir>/vault-cache/`. Temp
 * files live in the same directory so rename is atomic. Individual operations
 * are serialized; callers performing read-modify-write use their own mutex.
 * The directory is excluded from Android Auto Backup and device transfer.
 */
class PasswordVaultCacheStore(
    private val filesDir: File,
    private val fileOps: LocalBackupFileOps = DefaultLocalBackupFileOps
) : VaultCacheStore {
    private val ioLock = Any()

    val cacheDirectory: File
        get() = File(filesDir, CACHE_DIR_NAME)

    fun entryFile(address: String): File {
        return File(cacheDirectory, VaultCacheAddress.fileName(address))
    }

    override fun read(address: String): VaultCacheReadResult {
        val normalized = VaultCacheAddress.normalize(address)
            ?: return VaultCacheReadResult.Corrupt("Invalid BLE address")
        synchronized(ioLock) {
            return try {
                val file = entryFile(normalized)
                if (!file.exists()) {
                    VaultCacheReadResult.Missing
                } else if (!file.isFile) {
                    VaultCacheReadResult.Corrupt("Cache entry is not a regular file")
                } else if (file.length() > PasswordBackupJson.MAX_JSON_BYTES) {
                    VaultCacheReadResult.Corrupt("Cache entry is too large")
                } else {
                    val text = file.readText(Charsets.UTF_8)
                    VaultCacheReadResult.Loaded(VaultCacheEnvelopeJson.decode(text, normalized))
                }
            } catch (e: VaultCacheLegacyException) {
                VaultCacheReadResult.Legacy("Legacy cache entry has no revision")
            } catch (e: LocalBackupFormatException) {
                VaultCacheReadResult.Corrupt("Cache entry is invalid")
            } catch (e: IOException) {
                VaultCacheReadResult.Corrupt("Cache entry could not be read")
            } catch (e: SecurityException) {
                VaultCacheReadResult.Corrupt("Cache entry could not be read")
            }
        }
    }

    override fun write(entry: VaultCacheEntry) {
        val normalized = VaultCacheAddress.normalize(entry.address)
            ?: throw IllegalArgumentException("Invalid BLE address")
        require(normalized == entry.address) { "Address must be normalized" }
        val bytes = VaultCacheEnvelopeJson.encode(entry).toByteArray(Charsets.UTF_8)
        synchronized(ioLock) {
            fileOps.ensureDirectory(cacheDirectory)
            val temp = try {
                File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, cacheDirectory)
            } catch (e: IOException) {
                throw IOException("Unable to create vault cache temp file", e)
            }
            try {
                fileOps.writeAndSync(temp, bytes)
                fileOps.replace(temp, entryFile(normalized))
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("Vault cache write failed: ${e.javaClass.simpleName}", e)
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
    }

    override fun delete(address: String): Boolean {
        val normalized = VaultCacheAddress.normalize(address) ?: return false
        synchronized(ioLock) {
            val file = entryFile(normalized)
            return file.isFile && file.delete()
        }
    }

    override fun listAddresses(): List<String> {
        synchronized(ioLock) {
            val dir = cacheDirectory
            if (!dir.isDirectory) return emptyList()
            return dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".json") }
                ?.mapNotNull { file ->
                    val candidate = file.name.removeSuffix(".json").replace('-', ':')
                    VaultCacheAddress.normalize(candidate)
                }
                ?.sorted()
                ?: emptyList()
        }
    }

    companion object {
        const val CACHE_DIR_NAME = "vault-cache"
        private const val TEMP_PREFIX = "vault-cache-"
        private const val TEMP_SUFFIX = ".tmp"
    }
}
