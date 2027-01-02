// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Base64

class PasswordBackupExportTest {

    private val base64 = Base64TextEncoder { bytes ->
        Base64.getEncoder().encodeToString(bytes)
    }

    private fun entry(
        meta: VaultMeta,
        records: List<VaultRecord>,
        deviceName: String,
        revision: ULong,
        savedAt: String = "2026-12-26T13:14:15Z"
    ): VaultCacheEntry = createCacheEntryFromKeyboard(
        address = "AA:BB:CC:DD:EE:FF",
        revision = revision,
        deviceName = deviceName,
        savedAt = savedAt,
        meta = meta,
        records = records
    )

    private fun extractString(json: String, key: String, from: Int = 0, to: Int = json.length): String {
        val marker = "\"$key\": \""
        val ifrom = json.indexOf(marker, from)
        assertTrue("Missing key $key from=$from to=$to", ifrom in from until to)
        val start = ifrom + marker.length
        val end = json.indexOf('"', start)
        assertTrue(end in start until to)
        return json.substring(start, end)
    }

    @Test
    fun jsonSchemaKeysOrderAndBase64MatchRawBlobs() {
        val metaBytes = buildMetaBytes(iterations = 55555L)
        val meta = VaultMetaParser.parse(metaBytes)
        val nonce1 = ByteArray(12) { (it + 1).toByte() }
        val cipher1 = ByteArray(9) { (it + 3).toByte() }
        val tag1 = ByteArray(16) { (it + 5).toByte() }
        val record1Bytes = buildRecordBytes(
            name = "a\"b\\c",
            nonce = nonce1,
            ciphertext = cipher1,
            tag = tag1
        )
        val record1 = VaultRecordParser.parse(record1Bytes)

        val nonce2 = ByteArray(12) { 0x21 }
        val cipher2 = ByteArray(16) { 0x22 }
        val tag2 = ByteArray(16) { 0x23 }
        val record2Bytes = buildRecordBytes(
            name = "Email Account",
            nonce = nonce2,
            ciphertext = cipher2,
            tag = tag2
        )
        val record2 = VaultRecordParser.parse(record2Bytes)

        val revision = 12345678901234567890UL
        val output = PasswordBackupExport.buildPayloadFromCache(
            entry = entry(
                meta = meta,
                records = listOf(record1, record2),
                deviceName = "KB \"A\"\n\\B",
                revision = revision
            ),
            exportedAt = "2026-12-26T13:14:15Z",
            base64 = base64
        )

        // Exact key order (top-level, then each record).
        val keyRegex = Regex("\"([a-z_]+)\":")
        val keys = keyRegex.findAll(output).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf(
                "format", "version", "vault_revision", "exported_at", "device",
                "vault_meta", "records",
                "name", "nonce", "ciphertext", "tag", "raw_record",
                "name", "nonce", "ciphertext", "tag", "raw_record"
            ),
            keys
        )

        // No plaintext-password, cryptographic-secret, or numeric ID fields.
        val keySet = keys.toSet()
        assertEquals(
            setOf(
                "format", "version", "vault_revision", "exported_at", "device",
                "vault_meta", "records",
                "name", "nonce", "ciphertext", "tag", "raw_record"
            ),
            keySet
        )
        assertFalse(keySet.contains("id"))
        assertFalse(keySet.contains("password"))
        assertFalse(keySet.contains("plaintext"))
        assertFalse(keySet.contains("local_password"))
        assertFalse(keySet.contains("kek"))
        assertFalse(keySet.contains("decrypt"))
        assertFalse(output.contains("\"id\""))

        // Header field values and escaping.
        assertTrue(output.contains("\"format\": \"esp32_keyboard_password_backup\""))
        assertTrue(output.contains("\"version\": 3,"))
        assertTrue(output.contains("\"vault_revision\": 12345678901234567890,"))
        assertTrue(output.contains("\"exported_at\": \"2026-12-26T13:14:15Z\""))
        assertTrue(output.contains("\"device\": \"KB \\\"A\\\"\\n\\\\B\""))
        assertTrue(output.contains("\"name\": \"a\\\"b\\\\c\""))
        assertTrue(output.contains("\"name\": \"Email Account\""))

        // Base64 fields decode to exact raw bytes.
        assertArrayEquals(metaBytes, Base64.getDecoder().decode(extractString(output, "vault_meta")))

        val record1Start = output.indexOf("\"name\": \"a\\\"b\\\\c\"")
        val secondRecordStart = output.indexOf("\"name\": \"Email Account\"")
        assertTrue(record1Start >= 0 && secondRecordStart > record1Start)

        assertArrayEquals(nonce1, Base64.getDecoder().decode(extractString(output, "nonce", record1Start, secondRecordStart)))
        assertArrayEquals(cipher1, Base64.getDecoder().decode(extractString(output, "ciphertext", record1Start, secondRecordStart)))
        assertArrayEquals(tag1, Base64.getDecoder().decode(extractString(output, "tag", record1Start, secondRecordStart)))
        assertArrayEquals(record1Bytes, Base64.getDecoder().decode(extractString(output, "raw_record", record1Start, secondRecordStart)))

        assertArrayEquals(nonce2, Base64.getDecoder().decode(extractString(output, "nonce", secondRecordStart)))
        assertArrayEquals(cipher2, Base64.getDecoder().decode(extractString(output, "ciphertext", secondRecordStart)))
        assertArrayEquals(tag2, Base64.getDecoder().decode(extractString(output, "tag", secondRecordStart)))
        assertArrayEquals(record2Bytes, Base64.getDecoder().decode(extractString(output, "raw_record", secondRecordStart)))
    }

    @Test
    fun emptyInitializedVaultExportsMetaAndEmptyRecords() {
        val metaBytes = buildMetaBytes()
        val meta = VaultMetaParser.parse(metaBytes)
        val json = PasswordBackupExport.buildPayloadFromCache(
            entry = entry(
                meta = meta,
                records = emptyList(),
                deviceName = "Keyboard",
                revision = 7UL
            ),
            exportedAt = "2026-12-26T13:14:15Z",
            base64 = base64
        )
        assertTrue(json.contains("\"version\": 3,"))
        assertTrue(json.contains("\"vault_revision\": 7,"))
        assertTrue(json.contains("\"records\": []"))
        assertFalse(json.contains("\"id\""))
        val keys = Regex("\"([a-z_]+)\":").findAll(json).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf(
                "format", "version", "vault_revision", "exported_at", "device",
                "vault_meta", "records"
            ),
            keys
        )
        assertArrayEquals(metaBytes, Base64.getDecoder().decode(extractString(json, "vault_meta")))
    }

    @Test
    fun onlyValidRecordsAreIncludedInOrderAndCorruptNamesAreNotSerialized() {
        val meta = buildValidMeta()
        val first = buildValidRecord(name = "Alpha")
        val second = buildValidRecord(name = "OnlyValid")
        val json = PasswordBackupExport.buildPayloadFromCache(
            entry = entry(
                meta = meta,
                records = listOf(first, second),
                deviceName = "Keyboard",
                revision = 9UL
            ),
            exportedAt = "2026-12-26T13:14:15Z",
            base64 = base64
        )
        val names = Regex("\"name\": \"([^\"]+)\"").findAll(json)
            .map { it.groupValues[1] }
            .toList()
        assertEquals(listOf("Alpha", "OnlyValid"), names)
        assertFalse(json.contains("\"id\""))
        assertFalse(json.contains("corrupt"))
        assertFalse(json.contains("Missing"))
        assertFalse(json.contains("Bad"))
    }

    @Test
    fun exportGateBlocksMissingCacheAndUnsupportedFirmware() {
        val missing = PasswordVaultExportGate.evaluate(
            ExportGateInput(VaultCacheReadResult.Missing, firmwareUnsupported = false)
        )
        assertFalse(missing.allowed)
        assertEquals(ExportGateReason.NO_CACHE, missing.reason)
        val loaded = VaultCacheReadResult.Loaded(
            entry(
                meta = buildValidMeta(),
                records = emptyList(),
                deviceName = "Keyboard",
                revision = 1UL
            )
        )
        assertTrue(
            PasswordVaultExportGate.evaluate(
                ExportGateInput(loaded, firmwareUnsupported = false)
            ).allowed
        )
        val unsupported = PasswordVaultExportGate.evaluate(
            ExportGateInput(loaded, firmwareUnsupported = true)
        )
        assertFalse(unsupported.allowed)
        assertEquals(ExportGateReason.UNSUPPORTED_FIRMWARE, unsupported.reason)
    }

    @Test
    fun utf8RoundTripAndNonAsciiDeviceName() {
        val json = PasswordBackupExport.buildPayloadFromCache(
            entry = entry(
                meta = buildValidMeta(),
                records = emptyList(),
                deviceName = "键盘",
                revision = 1UL
            ),
            exportedAt = "2026-12-26T13:14:15Z",
            base64 = base64
        )
        val bytes = json.toByteArray(Charsets.UTF_8)
        assertEquals(json, bytes.toString(Charsets.UTF_8))
        assertTrue(json.contains("\"device\": \"键盘\""))
    }

    @Test
    fun timestampsAreIso8601AndFilenameUsesLocalFormat() {
        val utcClock = Clock.fixed(Instant.parse("2026-12-26T13:14:15Z"), ZoneOffset.UTC)
        assertEquals(
            "2026-12-26T13:14:15Z",
            PasswordBackupExport.exportTimestamp(utcClock)
        )
        val plus8Clock = Clock.fixed(Instant.parse("2026-12-26T13:14:15Z"), ZoneOffset.ofHours(8))
        assertEquals(
            "2026-12-26T21:14:15+08:00",
            PasswordBackupExport.exportTimestamp(plus8Clock)
        )
        assertEquals(
            "esp32-keyboard-password-backup-20261226-211415.json",
            PasswordBackupExport.suggestFileName(LocalDateTime.of(2026, 12, 26, 21, 14, 15))
        )
    }

    @Test
    fun resultFileNameFallsBackWhenPendingNameWasLost() {
        val now = LocalDateTime.of(2026, 12, 26, 21, 14, 15)
        assertEquals(
            "chosen-name.json",
            PasswordBackupExport.resolveResultFileName("chosen-name.json", now)
        )
        assertEquals(
            "esp32-keyboard-password-backup-20261226-211415.json",
            PasswordBackupExport.resolveResultFileName(null, now)
        )
        assertEquals(
            "esp32-keyboard-password-backup-20261226-211415.json",
            PasswordBackupExport.resolveResultFileName("   ", now)
        )
    }
}
