// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import java.time.Clock
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Base64 encoder abstraction. Android supplies android.util.Base64.NO_WRAP,
 * while JVM unit tests can supply java.util.Base64.
 */
fun interface Base64TextEncoder {
    fun encode(bytes: ByteArray): String
}

/**
 * Builds the encrypted vault backup JSON document without relying on
 * Android's org.json stubs. Field order matches the documented schema.
 */
object PasswordBackupJson {
    const val FORMAT = "esp32_keyboard_password_backup"
    const val VERSION = 1

    fun build(
        vaultMeta: VaultMeta,
        records: List<VaultRecord>,
        deviceName: String,
        exportedAt: String,
        base64: Base64TextEncoder
    ): String {
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"format\": \"").append(escape(FORMAT)).append("\",\n")
        builder.append("  \"version\": ").append(VERSION).append(",\n")
        builder.append("  \"exported_at\": \"").append(escape(exportedAt)).append("\",\n")
        builder.append("  \"device\": \"").append(escape(deviceName)).append("\",\n")
        builder.append("  \"vault_meta\": \"")
            .append(escape(base64.encode(vaultMeta.raw)))
            .append("\",\n")
        if (records.isEmpty()) {
            builder.append("  \"records\": []\n")
        } else {
            builder.append("  \"records\": [\n")
            records.forEachIndexed { index, record ->
                builder.append("    {\n")
                builder.append("      \"id\": ").append(record.id).append(",\n")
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
        return builder.toString()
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
 * Pure export helpers: builds the JSON from UI state, suggests a filename and
 * formats the ISO-8601 export timestamp.
 */
object PasswordBackupExport {
    fun buildPayload(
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
        return PasswordBackupJson.build(meta, records, deviceName, exportedAt, base64)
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
