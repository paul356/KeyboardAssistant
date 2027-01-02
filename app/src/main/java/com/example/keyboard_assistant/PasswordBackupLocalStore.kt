// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class LocalBackupFormatException(message: String) : Exception(message)

/**
 * App-private envelope holding the latest encrypted vault snapshot. The
 * [payload] field is byte-for-byte the same v2 backup JSON that explicit
 * export produces; metadata is kept alongside it in a single JSON document
 * so an overwrite is atomic (one temp file + rename).
 */
data class LocalVaultBackup(
    val localSnapshotSchema: Int,
    val savedAt: String,
    val recordCount: Int,
    val deviceName: String,
    val payloadSchemaVersion: Int,
    val payload: String
) {
    companion object {
        const val SCHEMA_VERSION = 1
    }
}

sealed interface LocalBackupReadResult {
    data object Missing : LocalBackupReadResult
    data class Loaded(val backup: LocalVaultBackup) : LocalBackupReadResult
    data class Corrupt(val reason: String) : LocalBackupReadResult
}

sealed interface LocalBackupStatus {
    data object None : LocalBackupStatus
    data class Saved(
        val savedAt: String,
        val recordCount: Int,
        val deviceName: String
    ) : LocalBackupStatus
    data class Failed(
        val message: String,
        val lastSaved: Saved? = null
    ) : LocalBackupStatus
}

sealed interface LocalBackupResult {
    data object Skipped : LocalBackupResult
    data class Saved(val backup: LocalVaultBackup) : LocalBackupResult
    data class Failed(
        val errorClassName: String,
        val previous: LocalVaultBackup?
    ) : LocalBackupResult
}

fun LocalVaultBackup.toSavedStatus(): LocalBackupStatus.Saved {
    return LocalBackupStatus.Saved(
        savedAt = savedAt,
        recordCount = recordCount,
        deviceName = deviceName
    )
}

object LocalBackupStatusReducer {
    fun apply(current: LocalBackupStatus, result: LocalBackupResult): LocalBackupStatus {
        return when (result) {
            LocalBackupResult.Skipped -> current
            is LocalBackupResult.Saved -> result.backup.toSavedStatus()
            is LocalBackupResult.Failed -> {
                val lastSaved = result.previous?.toSavedStatus()
                    ?: (current as? LocalBackupStatus.Saved)
                    ?: (current as? LocalBackupStatus.Failed)?.lastSaved
                LocalBackupStatus.Failed(
                    message = if (lastSaved != null) {
                        "Local backup failed; previous backup kept"
                    } else {
                        "Local backup failed"
                    },
                    lastSaved = lastSaved
                )
            }
        }
    }
}

data class LocalBackupStatusText(
    val message: String,
    val lastSavedMessage: String? = null,
    val isError: Boolean = false
)

object LocalBackupStatusFormatter {
    fun format(status: LocalBackupStatus): LocalBackupStatusText {
        return when (status) {
            LocalBackupStatus.None -> LocalBackupStatusText("No local backup yet")
            is LocalBackupStatus.Saved -> LocalBackupStatusText(savedMessage(status))
            is LocalBackupStatus.Failed -> LocalBackupStatusText(
                message = status.message,
                lastSavedMessage = status.lastSaved?.let { saved ->
                    "Last local backup · ${recordLabel(saved.recordCount)} · ${saved.savedAt}"
                },
                isError = true
            )
        }
    }

    private fun savedMessage(status: LocalBackupStatus.Saved): String {
        return "Local backup saved · ${recordLabel(status.recordCount)} · ${status.savedAt}"
    }

    private fun recordLabel(count: Int): String {
        return if (count == 1) "1 record" else "$count records"
    }
}

/**
 * Serializes/parses the single-file App-private envelope JSON. Payload stays a
 * JSON string so it can be compared byte-for-byte with explicit export output.
 * Malformed/tampered input maps to [LocalBackupFormatException] without
 * including any payload data in the reason.
 */
object LocalBackupEnvelopeJson {
    fun encode(backup: LocalVaultBackup): String {
        val builder = StringBuilder(backup.payload.length + 256)
        builder.append("{\n")
        builder.append("  \"local_snapshot_schema\": ")
            .append(backup.localSnapshotSchema)
            .append(",\n")
        builder.append("  \"saved_at\": \"")
            .append(PasswordBackupJson.escape(backup.savedAt))
            .append("\",\n")
        builder.append("  \"record_count\": ")
            .append(backup.recordCount)
            .append(",\n")
        builder.append("  \"device\": \"")
            .append(PasswordBackupJson.escape(backup.deviceName))
            .append("\",\n")
        builder.append("  \"payload_schema_version\": ")
            .append(backup.payloadSchemaVersion)
            .append(",\n")
        builder.append("  \"payload\": \"")
            .append(PasswordBackupJson.escape(backup.payload))
            .append("\"\n")
        builder.append("}\n")
        return builder.toString()
    }

    fun decode(json: String): LocalVaultBackup {
        if (json.length > PasswordBackupJson.MAX_JSON_BYTES ||
            json.toByteArray(Charsets.UTF_8).size > PasswordBackupJson.MAX_JSON_BYTES
        ) {
            invalid()
        }
        val root = BackupJsonParser(json).parse()
        val obj = root as? BackupJsonValue.JsonObject ?: invalid()
        val schema = obj.requiredLong("local_snapshot_schema")
        if (schema != LocalVaultBackup.SCHEMA_VERSION.toLong()) invalid()
        val savedAt = obj.requiredString("saved_at")
        if (savedAt.isBlank()) invalid()
        val recordCountLong = obj.requiredLong("record_count")
        if (recordCountLong < 0 || recordCountLong > Int.MAX_VALUE) invalid()
        val recordCount = recordCountLong.toInt()
        val deviceName = obj.requiredString("device")
        val payloadSchemaVersionLong = obj.requiredLong("payload_schema_version")
        if (payloadSchemaVersionLong != PasswordBackupJson.LEGACY_VERSION.toLong()) invalid()
        val payload = obj.requiredString("payload")
        if (payload.isBlank()) invalid()

        val payloadObj = BackupJsonParser(payload).parse() as? BackupJsonValue.JsonObject ?: invalid()
        if (payloadObj.requiredString("format") != PasswordBackupJson.FORMAT) invalid()
        if (payloadObj.requiredLong("version") != PasswordBackupJson.LEGACY_VERSION.toLong()) invalid()
        if (payloadObj.requiredString("exported_at") != savedAt) invalid()
        if (payloadObj.requiredString("device") != deviceName) invalid()
        if (payloadObj.requiredString("vault_meta").isEmpty()) invalid()
        val records = (payloadObj.fields["records"] as? BackupJsonValue.JsonArray)?.items ?: invalid()
        if (records.size != recordCount) invalid()
        for (record in records) {
            val recordObj = record as? BackupJsonValue.JsonObject ?: invalid()
            recordObj.requiredString("name")
            recordObj.requiredString("nonce")
            recordObj.requiredString("ciphertext")
            recordObj.requiredString("tag")
            recordObj.requiredString("raw_record")
        }

        return LocalVaultBackup(
            localSnapshotSchema = schema.toInt(),
            savedAt = savedAt,
            recordCount = recordCount,
            deviceName = deviceName,
            payloadSchemaVersion = payloadSchemaVersionLong.toInt(),
            payload = payload
        )
    }

    private fun invalid(): Nothing = throw LocalBackupFormatException("Invalid local backup snapshot")

    private fun BackupJsonValue.JsonObject.requiredString(key: String): String {
        return (fields[key] as? BackupJsonValue.JsonString)?.value ?: invalid()
    }

    private fun BackupJsonValue.JsonObject.requiredLong(key: String): Long {
        val raw = (fields[key] as? BackupJsonValue.JsonNumber)?.raw ?: invalid()
        return raw.toLongOrNull() ?: invalid()
    }
}

internal sealed interface BackupJsonValue {
    data class JsonObject(val fields: Map<String, BackupJsonValue>) : BackupJsonValue
    data class JsonArray(val items: List<BackupJsonValue>) : BackupJsonValue
    data class JsonString(val value: String) : BackupJsonValue
    data class JsonNumber(val raw: String) : BackupJsonValue
    data class JsonBoolean(val value: Boolean) : BackupJsonValue
    data object JsonNull : BackupJsonValue
}

internal class BackupJsonParser(
    private val text: String,
    private val errorMessage: String = "Invalid local backup snapshot"
) {
    private var pos = 0
    private var depth = 0

    fun parse(): BackupJsonValue {
        skipWhitespace()
        val value = parseValue()
        skipWhitespace()
        if (pos != text.length) fail()
        return value
    }

    private fun parseValue(): BackupJsonValue {
        if (pos >= text.length) fail()
        return when (val c = text[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> BackupJsonValue.JsonString(parseString())
            't' -> {
                expectLiteral("true")
                BackupJsonValue.JsonBoolean(true)
            }
            'f' -> {
                expectLiteral("false")
                BackupJsonValue.JsonBoolean(false)
            }
            'n' -> {
                expectLiteral("null")
                BackupJsonValue.JsonNull
            }
            '-', in '0'..'9' -> BackupJsonValue.JsonNumber(parseNumber())
            else -> fail()
        }
    }

    private fun parseObject(): BackupJsonValue.JsonObject {
        enter()
        pos++
        skipWhitespace()
        val fields = LinkedHashMap<String, BackupJsonValue>()
        if (pos < text.length && text[pos] == '}') {
            pos++
            leave()
            return BackupJsonValue.JsonObject(fields)
        }
        while (true) {
            skipWhitespace()
            if (pos >= text.length || text[pos] != '"') fail()
            val key = parseString()
            if (fields.containsKey(key)) fail()
            skipWhitespace()
            if (pos >= text.length || text[pos] != ':') fail()
            pos++
            skipWhitespace()
            fields[key] = parseValue()
            skipWhitespace()
            if (pos >= text.length) fail()
            when (text[pos]) {
                ',' -> pos++
                '}' -> {
                    pos++
                    leave()
                    return BackupJsonValue.JsonObject(fields)
                }
                else -> fail()
            }
        }
    }

    private fun parseArray(): BackupJsonValue.JsonArray {
        enter()
        pos++
        skipWhitespace()
        val items = ArrayList<BackupJsonValue>()
        if (pos < text.length && text[pos] == ']') {
            pos++
            leave()
            return BackupJsonValue.JsonArray(items)
        }
        while (true) {
            skipWhitespace()
            items.add(parseValue())
            skipWhitespace()
            if (pos >= text.length) fail()
            when (text[pos]) {
                ',' -> pos++
                ']' -> {
                    pos++
                    leave()
                    return BackupJsonValue.JsonArray(items)
                }
                else -> fail()
            }
        }
    }

    private fun parseString(): String {
        if (pos >= text.length || text[pos] != '"') fail()
        pos++
        val out = StringBuilder()
        while (pos < text.length) {
            val c = text[pos++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> {
                    if (pos >= text.length) fail()
                    when (val escape = text[pos++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (pos + 4 > text.length) fail()
                            val hex = text.substring(pos, pos + 4)
                            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                                fail()
                            }
                            out.append(hex.toInt(16).toChar())
                            pos += 4
                        }
                        else -> fail()
                    }
                }
                else -> {
                    if (c < ' ') fail()
                    out.append(c)
                }
            }
        }
        fail()
    }

    private fun parseNumber(): String {
        val start = pos
        if (text[pos] == '-') pos++
        if (pos >= text.length || text[pos] !in '0'..'9') fail()
        if (text[pos] == '0') {
            pos++
        } else {
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        if (pos < text.length && text[pos] == '.') {
            pos++
            if (pos >= text.length || text[pos] !in '0'..'9') fail()
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
            pos++
            if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
            if (pos >= text.length || text[pos] !in '0'..'9') fail()
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        return text.substring(start, pos)
    }

    private fun expectLiteral(literal: String) {
        if (!text.startsWith(literal, pos)) fail()
        pos += literal.length
    }

    private fun skipWhitespace() {
        while (pos < text.length) {
            when (text[pos]) {
                ' ', '\t', '\n', '\r' -> pos++
                else -> return
            }
        }
    }

    private fun enter() {
        depth++
        if (depth > MAX_DEPTH) fail()
    }

    private fun leave() {
        depth--
    }

    private fun fail(): Nothing = throw LocalBackupFormatException(errorMessage)

    companion object {
        private const val MAX_DEPTH = 64
    }
}

/** File-level operations injected into [PasswordBackupLocalStore] for tests. */
interface LocalBackupFileOps {
    fun ensureDirectory(directory: File)
    fun writeAndSync(file: File, bytes: ByteArray)
    fun replace(temp: File, target: File)
}

object DefaultLocalBackupFileOps : LocalBackupFileOps {
    override fun ensureDirectory(directory: File) {
        if (directory.isDirectory) return
        if (!directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Unable to create local backup directory")
        }
    }

    override fun writeAndSync(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
    }

    override fun replace(temp: File, target: File) {
        val source = temp.toPath()
        val destination = target.toPath()
        try {
            Files.move(
                source,
                destination,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

interface LocalBackupStore {
    fun write(backup: LocalVaultBackup)
    fun read(): LocalBackupReadResult
    fun delete(): Boolean
}

/**
 * App-private single-snapshot store under `<filesDir>/vault-backup/`. The
 * dedicated subdirectory is excluded from Android Auto Backup and device
 * transfer (see backup_rules.xml / data_extraction_rules.xml); temp files
 * live in the same directory so rename is atomic on the same filesystem.
 * Writes go to a temp file, are flushed/fsynced, then atomically renamed over
 * the target, so a failed write never touches the previous valid snapshot.
 */
class PasswordBackupLocalStore(
    private val filesDir: File,
    private val fileName: String = DEFAULT_FILE_NAME,
    private val fileOps: LocalBackupFileOps = DefaultLocalBackupFileOps
) : LocalBackupStore {
    init {
        require(
            fileName.isNotBlank() &&
                fileName != "." &&
                fileName != ".." &&
                !fileName.contains('/') &&
                !fileName.contains('\\')
        ) { "Invalid local backup file name" }
    }

    val backupDirectory: File
        get() = File(filesDir, BACKUP_DIR_NAME)

    val snapshotFile: File
        get() = File(backupDirectory, fileName)

    override fun write(backup: LocalVaultBackup) {
        val bytes = LocalBackupEnvelopeJson.encode(backup).toByteArray(Charsets.UTF_8)
        fileOps.ensureDirectory(backupDirectory)
        val temp = try {
            File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, backupDirectory)
        } catch (e: IOException) {
            throw IOException("Unable to create local backup temp file", e)
        }
        try {
            fileOps.writeAndSync(temp, bytes)
            fileOps.replace(temp, snapshotFile)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Local backup write failed: ${e.javaClass.simpleName}", e)
        } finally {
            if (temp.exists()) {
                temp.delete()
            }
        }
    }

    override fun read(): LocalBackupReadResult {
        return try {
            val target = snapshotFile
            if (!target.exists()) {
                LocalBackupReadResult.Missing
            } else if (!target.isFile) {
                LocalBackupReadResult.Corrupt("Snapshot is not a regular file")
            } else if (target.length() > PasswordBackupJson.MAX_JSON_BYTES) {
                LocalBackupReadResult.Corrupt("Snapshot is too large")
            } else {
                val text = target.readText(Charsets.UTF_8)
                LocalBackupReadResult.Loaded(LocalBackupEnvelopeJson.decode(text))
            }
        } catch (e: LocalBackupFormatException) {
            LocalBackupReadResult.Corrupt("Snapshot metadata is invalid")
        } catch (e: IOException) {
            LocalBackupReadResult.Corrupt("Snapshot could not be read")
        } catch (e: SecurityException) {
            LocalBackupReadResult.Corrupt("Snapshot could not be read")
        }
    }

    override fun delete(): Boolean {
        val target = snapshotFile
        return target.isFile && target.delete()
    }

    companion object {
        const val BACKUP_DIR_NAME = "vault-backup"
        const val DEFAULT_FILE_NAME = "latest.json"
        private const val TEMP_PREFIX = "vault-local-backup-"
        private const val TEMP_SUFFIX = ".tmp"
    }
}
