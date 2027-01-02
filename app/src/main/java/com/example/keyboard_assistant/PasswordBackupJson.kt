// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import java.time.Clock
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Locale

/**
 * Base64 encoder abstraction. Android supplies android.util.Base64.NO_WRAP,
 * while JVM unit tests can supply java.util.Base64.
 */
fun interface Base64TextEncoder {
    fun encode(bytes: ByteArray): String
}

class PasswordBackupFormatException(message: String) : Exception(message)

/**
 * Unsigned 64-bit vault revision encoding rules shared by the v3 JSON schema,
 * cache persistence and the kind-3 firmware payload.
 */
object VaultRevisionCodec {
    const val MAX_DECIMAL_LENGTH = 20

    /** Strict unsigned decimal: digits only, no sign, no leading zeros, <= 2^64-1. */
    fun parseDecimal(text: String): ULong? {
        if (text.isEmpty() || text.length > MAX_DECIMAL_LENGTH) return null
        if (text.length > 1 && text[0] == '0') return null
        for (ch in text) {
            if (ch !in '0'..'9') return null
        }
        return text.toULongOrNull()
    }

    /** JSON numbers must be integer literals; fractions/exponents/signs are rejected. */
    fun parseJsonNumber(raw: String): ULong? = parseDecimal(raw)

    fun encodeDecimal(value: ULong): String = value.toString()

    fun decodeUInt64LE(bytes: ByteArray): ULong? {
        if (bytes.size != 8) return null
        var value = 0UL
        for (i in 7 downTo 0) {
            value = (value shl 8) or (bytes[i].toULong() and 0xFFUL)
        }
        return value
    }

    fun encodeUInt64LE(value: ULong): ByteArray {
        val out = ByteArray(8)
        for (i in 0 until 8) {
            out[i] = ((value shr (8 * i)) and 0xFFUL).toByte()
        }
        return out
    }
}

internal object StrictBase64 {
    private const val ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun decode(text: String): ByteArray {
        if (text.length % 4 != 0) invalid()
        var padding = 0
        if (text.endsWith("==")) {
            padding = 2
        } else if (text.endsWith("=")) {
            padding = 1
        }
        for ((index, ch) in text.withIndex()) {
            if (ch == '=') {
                if (index < text.length - padding) invalid()
            } else if (ch !in ALPHABET) {
                invalid()
            }
        }
        val decoded = try {
            Base64.getDecoder().decode(text)
        } catch (e: IllegalArgumentException) {
            invalid()
        }
        if (Base64.getEncoder().encodeToString(decoded) != text) invalid()
        return decoded
    }

    private fun invalid(): Nothing = throw PasswordBackupFormatException("Invalid base64 encoding")
}

/**
 * Builds the encrypted vault backup JSON document without relying on
 * Android's org.json stubs. Field order matches the documented v3 schema:
 * format, version, vault_revision, exported_at, device, vault_meta, records.
 */
object PasswordBackupJson {
    const val FORMAT = "esp32_keyboard_password_backup"
    const val VERSION = 3
    const val LEGACY_VERSION = 2
    const val MAX_RECORDS = 255
    const val MAX_JSON_BYTES = 256 * 1024

    fun build(
        vaultMeta: VaultMeta,
        records: List<VaultRecord>,
        deviceName: String,
        exportedAt: String,
        vaultRevision: ULong,
        base64: Base64TextEncoder
    ): String {
        validatePayloadInputs(vaultMeta, records)
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"format\": \"").append(escape(FORMAT)).append("\",\n")
        builder.append("  \"version\": ").append(VERSION).append(",\n")
        builder.append("  \"vault_revision\": ")
            .append(VaultRevisionCodec.encodeDecimal(vaultRevision))
            .append(",\n")
        builder.append("  \"exported_at\": \"").append(escape(exportedAt)).append("\",\n")
        builder.append("  \"device\": \"").append(escape(deviceName)).append("\",\n")
        appendBody(builder, vaultMeta, records, base64)
        val json = builder.toString()
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) {
            "Password backup exceeds $MAX_JSON_BYTES bytes"
        }
        return json
    }

    /**
     * Legacy v2 document used only by the old-firmware single-snapshot path and
     * legacy migration tests. New caches and explicit exports always use [build].
     */
    fun buildLegacyV2(
        vaultMeta: VaultMeta,
        records: List<VaultRecord>,
        deviceName: String,
        exportedAt: String,
        base64: Base64TextEncoder
    ): String {
        validatePayloadInputs(vaultMeta, records)
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"format\": \"").append(escape(FORMAT)).append("\",\n")
        builder.append("  \"version\": ").append(LEGACY_VERSION).append(",\n")
        builder.append("  \"exported_at\": \"").append(escape(exportedAt)).append("\",\n")
        builder.append("  \"device\": \"").append(escape(deviceName)).append("\",\n")
        appendBody(builder, vaultMeta, records, base64)
        val json = builder.toString()
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) {
            "Legacy password backup exceeds $MAX_JSON_BYTES bytes"
        }
        return json
    }

    private fun appendBody(
        builder: StringBuilder,
        vaultMeta: VaultMeta,
        records: List<VaultRecord>,
        base64: Base64TextEncoder
    ) {
        builder.append("  \"vault_meta\": \"")
            .append(escape(base64.encode(vaultMeta.raw)))
            .append("\",\n")
        if (records.isEmpty()) {
            builder.append("  \"records\": []\n")
        } else {
            builder.append("  \"records\": [\n")
            records.forEachIndexed { index, record ->
                builder.append("    {\n")
                builder.append("      \"name\": \"").append(escape(record.name)).append("\",\n")
                builder.append("      \"nonce\": \"")
                    .append(escape(base64.encode(record.nonce)))
                    .append("\",\n")
                builder.append("      \"ciphertext\": \"")
                    .append(escape(base64.encode(record.ciphertext)))
                    .append("\",\n")
                builder.append("      \"tag\": \"")
                    .append(escape(base64.encode(record.tag)))
                    .append("\",\n")
                builder.append("      \"raw_record\": \"")
                    .append(escape(base64.encode(record.rawRecord)))
                    .append("\"\n")
                builder.append("    }")
                if (index != records.lastIndex) {
                    builder.append(",")
                }
                builder.append("\n")
            }
            builder.append("  ]\n")
        }
        builder.append("}\n")
    }

    internal fun validatePayloadInputs(
        vaultMeta: VaultMeta,
        records: List<VaultRecord>
    ) {
        require(vaultMeta.raw.size == PasswordVaultLimits.META_LENGTH) {
            "Vault metadata must be ${PasswordVaultLimits.META_LENGTH} bytes"
        }
        try {
            VaultMetaParser.parse(vaultMeta.raw)
        } catch (e: VaultFormatException) {
            throw IllegalArgumentException("Invalid vault metadata", e)
        }
        require(records.size <= MAX_RECORDS) {
            "Password backup exceeds $MAX_RECORDS records"
        }
        for (record in records) {
            val parsed = try {
                VaultRecordParser.parse(record.rawRecord)
            } catch (e: VaultFormatException) {
                throw IllegalArgumentException("Invalid raw record", e)
            }
            require(parsed.name == record.name) { "Record name does not match raw record" }
            require(parsed.nonce.contentEquals(record.nonce)) {
                "Record nonce does not match raw record"
            }
            require(parsed.ciphertext.contentEquals(record.ciphertext)) {
                "Record ciphertext does not match raw record"
            }
            require(parsed.tag.contentEquals(record.tag)) {
                "Record tag does not match raw record"
            }
        }
    }

    internal fun escape(value: String): String {
        val builder = StringBuilder(value.length + 2)
        for (c in value) {
            when (c) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\b' -> builder.append("\\b")
                '\u000C' -> builder.append("\\f")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> {
                    if (c < ' ') {
                        builder.append(String.format(Locale.ROOT, "\\u%04x", c.code))
                    } else {
                        builder.append(c)
                    }
                }
            }
        }
        return builder.toString()
    }
}

/**
 * Preview metadata returned by the strict backup parser. Never contains
 * plaintext passwords (backup documents only carry encrypted blobs).
 */
data class PasswordBackupPreview(
    val schemaVersion: Int,
    val sourceRevision: ULong?,
    val isLegacy: Boolean,
    val recordCount: Int,
    val exportedAt: String,
    val deviceName: String,
    val warnings: List<String>
)

/**
 * Validated backup document. Metadata and record raw bytes are preserved
 * byte-for-byte from the parsed Base64 fields; nothing is decrypted or
 * re-encrypted.
 */
data class ParsedPasswordBackup(
    val schemaVersion: Int,
    val sourceRevision: ULong?,
    val isLegacy: Boolean,
    val exportedAt: String,
    val deviceName: String,
    val meta: VaultMeta,
    val records: List<VaultRecord>,
    val warnings: List<String>
) {
    val recordCount: Int
        get() = records.size

    val preview: PasswordBackupPreview
        get() = PasswordBackupPreview(
            schemaVersion = schemaVersion,
            sourceRevision = sourceRevision,
            isLegacy = isLegacy,
            recordCount = recordCount,
            exportedAt = exportedAt,
            deviceName = deviceName,
            warnings = warnings
        )
}

/**
 * Strict parser for v3 backups and legacy v2 backups. Rejects malformed,
 * truncated, oversized, duplicate-key, unknown-field, wrong-type, invalid-name,
 * invalid-Base64 and inconsistent raw-record inputs.
 */
object PasswordBackupParser {
    private val V3_KEYS = setOf(
        "format", "version", "vault_revision", "exported_at", "device",
        "vault_meta", "records"
    )
    private val V2_KEYS = setOf(
        "format", "version", "exported_at", "device", "vault_meta", "records"
    )
    private val RECORD_KEYS = setOf("name", "nonce", "ciphertext", "tag", "raw_record")

    fun preview(json: String): PasswordBackupPreview = parse(json).preview

    fun parse(json: String): ParsedPasswordBackup {
        if (json.length > PasswordBackupJson.MAX_JSON_BYTES) invalid("Backup is too large")
        if (json.toByteArray(Charsets.UTF_8).size > PasswordBackupJson.MAX_JSON_BYTES) {
            invalid("Backup is too large")
        }
        val root = try {
            BackupJsonParser(json, "Invalid password backup JSON").parse()
        } catch (e: LocalBackupFormatException) {
            throw PasswordBackupFormatException("Invalid password backup JSON")
        }
        val obj = root as? BackupJsonValue.JsonObject ?: invalid("Backup root must be an object")

        val format = obj.stringField("format") ?: invalid("Missing format")
        if (format != PasswordBackupJson.FORMAT) invalid("Unknown backup format")
        val versionRaw = obj.rawNumberField("version") ?: invalid("Missing version")
        val version = when (versionRaw) {
            "3" -> 3
            "2" -> 2
            else -> invalid("Unsupported backup version")
        }
        val expectedKeys = if (version == 3) V3_KEYS else V2_KEYS
        if (obj.fields.keys != expectedKeys) invalid("Unexpected backup fields")

        val sourceRevision: ULong?
        val isLegacy: Boolean
        val warnings: List<String>
        if (version == 3) {
            val rawRevision = obj.rawNumberField("vault_revision")
                ?: invalid("Missing vault_revision")
            sourceRevision = VaultRevisionCodec.parseJsonNumber(rawRevision)
                ?: invalid("Invalid vault_revision")
            isLegacy = false
            warnings = emptyList()
        } else {
            // A v2 document never carries a revision; the exact key set above
            // already rejects a present vault_revision field.
            sourceRevision = null
            isLegacy = true
            warnings = listOf("Legacy v2 backup has no vault_revision")
        }

        val exportedAt = obj.stringField("exported_at") ?: invalid("Missing exported_at")
        if (exportedAt.isBlank()) invalid("exported_at must not be blank")
        val deviceName = obj.stringField("device") ?: invalid("Missing device")

        val metaBase64 = obj.stringField("vault_meta") ?: invalid("Missing vault_meta")
        val metaBytes = StrictBase64.decode(metaBase64)
        if (metaBytes.size != PasswordVaultLimits.META_LENGTH) {
            invalid("Vault metadata must be ${PasswordVaultLimits.META_LENGTH} bytes")
        }
        val meta = try {
            VaultMetaParser.parse(metaBytes)
        } catch (e: VaultFormatException) {
            invalid("Invalid vault metadata")
        }

        val recordsValue = obj.fields["records"] as? BackupJsonValue.JsonArray
            ?: invalid("Missing records")
        if (recordsValue.items.size > PasswordBackupJson.MAX_RECORDS) {
            invalid("Too many records")
        }
        val records = ArrayList<VaultRecord>(recordsValue.items.size)
        for (item in recordsValue.items) {
            val recordObj = item as? BackupJsonValue.JsonObject ?: invalid("Invalid record")
            if (recordObj.fields.keys != RECORD_KEYS) invalid("Unexpected record fields")
            val rawName = recordObj.stringField("name") ?: invalid("Missing record name")
            if (PasswordNameRules.trimAsciiSpaces(rawName) != rawName) {
                invalid("Record name has leading or trailing spaces")
            }
            val validation = PasswordNameRules.validate(rawName)
            if (validation !is PasswordNameValidation.Valid) {
                invalid("Invalid record name")
            }
            val nonce = StrictBase64.decode(
                recordObj.stringField("nonce") ?: invalid("Missing nonce")
            )
            val ciphertext = StrictBase64.decode(
                recordObj.stringField("ciphertext") ?: invalid("Missing ciphertext")
            )
            val tag = StrictBase64.decode(
                recordObj.stringField("tag") ?: invalid("Missing tag")
            )
            val rawBytes = StrictBase64.decode(
                recordObj.stringField("raw_record") ?: invalid("Missing raw_record")
            )
            if (rawBytes.size !in PasswordVaultLimits.RECORD_MIN_LENGTH..
                PasswordVaultLimits.RECORD_MAX_LENGTH
            ) {
                invalid("Invalid raw_record length")
            }
            val parsed = try {
                VaultRecordParser.parse(rawBytes)
            } catch (e: VaultFormatException) {
                invalid("Invalid raw_record")
            }
            if (parsed.name != rawName) invalid("Record name does not match raw_record")
            if (nonce.size != PasswordVaultLimits.NONCE_LENGTH ||
                !parsed.nonce.contentEquals(nonce)
            ) {
                invalid("Record nonce does not match raw_record")
            }
            if (ciphertext.size !in PasswordVaultLimits.CIPHERTEXT_MIN_LENGTH..
                PasswordVaultLimits.CIPHERTEXT_MAX_LENGTH ||
                !parsed.ciphertext.contentEquals(ciphertext)
            ) {
                invalid("Record ciphertext does not match raw_record")
            }
            if (tag.size != PasswordVaultLimits.TAG_LENGTH ||
                !parsed.tag.contentEquals(tag)
            ) {
                invalid("Record tag does not match raw_record")
            }
            records.add(parsed)
        }

        return ParsedPasswordBackup(
            schemaVersion = version,
            sourceRevision = sourceRevision,
            isLegacy = isLegacy,
            exportedAt = exportedAt,
            deviceName = deviceName,
            meta = meta,
            records = records,
            warnings = warnings
        )
    }

    private fun BackupJsonValue.JsonObject.stringField(key: String): String? {
        return (fields[key] as? BackupJsonValue.JsonString)?.value
    }

    private fun BackupJsonValue.JsonObject.rawNumberField(key: String): String? {
        return (fields[key] as? BackupJsonValue.JsonNumber)?.raw
    }

    private fun invalid(reason: String): Nothing {
        throw PasswordBackupFormatException(reason)
    }
}

/**
 * Pure export helpers: builds the JSON from UI state or a validated cache
 * entry, suggests a filename and formats the ISO-8601 export timestamp.
 */
object PasswordBackupExport {
    fun buildPayload(
        state: PasswordsUiState,
        deviceName: String,
        exportedAt: String,
        vaultRevision: ULong,
        base64: Base64TextEncoder
    ): String? {
        val meta: VaultMeta
        val records: List<VaultRecord>
        when (state) {
            is PasswordsUiState.Empty -> {
                meta = state.meta
                records = emptyList()
            }
            is PasswordsUiState.Records -> {
                meta = state.meta
                records = state.records
            }
            else -> return null
        }
        return PasswordBackupJson.build(
            meta,
            records,
            deviceName,
            exportedAt,
            vaultRevision,
            base64
        )
    }

    fun buildLegacyV2Payload(
        state: PasswordsUiState,
        deviceName: String,
        exportedAt: String,
        base64: Base64TextEncoder
    ): String? {
        val meta: VaultMeta
        val records: List<VaultRecord>
        when (state) {
            is PasswordsUiState.Empty -> {
                meta = state.meta
                records = emptyList()
            }
            is PasswordsUiState.Records -> {
                meta = state.meta
                records = state.records
            }
            else -> return null
        }
        return PasswordBackupJson.buildLegacyV2(
            meta,
            records,
            deviceName,
            exportedAt,
            base64
        )
    }

    fun buildPayloadFromCache(
        entry: VaultCacheEntry,
        exportedAt: String,
        base64: Base64TextEncoder
    ): String {
        return PasswordBackupJson.build(
            vaultMeta = entry.meta,
            records = entry.records,
            deviceName = entry.deviceName,
            exportedAt = exportedAt,
            vaultRevision = entry.localRevision,
            base64 = base64
        )
    }

    fun suggestFileName(now: LocalDateTime = LocalDateTime.now()): String {
        val stamp = now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT))
        return "esp32-keyboard-password-backup-$stamp.json"
    }

    /**
     * Resolves the filename to report after the SAF picker returns. If the
     * pending name was lost (for example after activity/process recreation),
     * fall back to a fresh valid suggested filename instead of dropping export.
     */
    fun resolveResultFileName(
        pendingFileName: String?,
        now: LocalDateTime = LocalDateTime.now()
    ): String {
        return pendingFileName?.takeIf { it.isNotBlank() } ?: suggestFileName(now)
    }

    fun exportTimestamp(clock: Clock = Clock.systemDefaultZone()): String {
        return OffsetDateTime.now(clock)
            .truncatedTo(ChronoUnit.SECONDS)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }
}
