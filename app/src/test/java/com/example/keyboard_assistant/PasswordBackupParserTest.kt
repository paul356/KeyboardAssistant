// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class PasswordBackupParserTest {

    private val base64 = Base64TextEncoder { bytes ->
        Base64.getEncoder().encodeToString(bytes)
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun validV3(
        revision: ULong = 5UL,
        device: String = "Keyboard",
        exportedAt: String = "2026-12-26T13:14:15Z",
        recordName: String = "Alpha"
    ): String {
        val record = buildValidRecord(name = recordName)
        return PasswordBackupJson.build(
            vaultMeta = buildValidMeta(),
            records = listOf(record),
            deviceName = device,
            exportedAt = exportedAt,
            vaultRevision = revision,
            base64 = base64
        )
    }

    private fun validV2(recordName: String = "Alpha"): String {
        return PasswordBackupJson.buildLegacyV2(
            vaultMeta = buildValidMeta(),
            records = listOf(buildValidRecord(name = recordName)),
            deviceName = "Keyboard",
            exportedAt = "2026-12-26T13:14:15Z",
            base64 = base64
        )
    }

    private fun assertRejects(json: String, label: String = "") {
        try {
            PasswordBackupParser.parse(json)
            throw AssertionError("Expected rejection: $label")
        } catch (e: PasswordBackupFormatException) {
            // Expected.
        }
    }

    private fun replaceFirst(json: String, old: String, new: String): String {
        val index = json.indexOf(old)
        assertTrue("Missing '$old'", index >= 0)
        return json.substring(0, index) + new + json.substring(index + old.length)
    }

    private fun withRecordCount(json: String, count: Int): String {
        val recordsMarker = "  \"records\": [\n"
        val start = json.indexOf(recordsMarker) + recordsMarker.length
        val end = json.indexOf("\n  ]\n", start)
        val recordChunk = json.substring(start, end).trimEnd('\n')
        val header = json.substring(0, json.indexOf(recordsMarker))
        val body = (0 until count).joinToString(",\n") { recordChunk }
        return header + recordsMarker + body + "\n  ]\n}\n"
    }

    private fun assertBuilderRejects(
        meta: VaultMeta = buildValidMeta(),
        records: List<VaultRecord> = listOf(buildValidRecord()),
        revision: ULong = 1UL,
        label: String
    ) {
        try {
            PasswordBackupJson.build(meta, records, "Keyboard", "2026-01-01T00:00:00Z", revision, base64)
            throw AssertionError("Expected builder rejection: $label")
        } catch (e: IllegalArgumentException) {
            // Expected.
        }
    }

    @Test
    fun v3RoundTripPreservesRawBytesAndPreview() {
        val max = ULong.MAX_VALUE
        val metaBytes = buildMetaBytes(iterations = 4242L)
        val meta = VaultMetaParser.parse(metaBytes)
        val nonce = ByteArray(12) { (it + 3).toByte() }
        val ciphertext = ByteArray(8) { (it + 7).toByte() }
        val tag = ByteArray(16) { (it + 11).toByte() }
        val recordBytes = buildRecordBytes(
            name = "a\"b\\c",
            nonce = nonce,
            ciphertext = ciphertext,
            tag = tag
        )
        val record = VaultRecordParser.parse(recordBytes)
        val json = PasswordBackupJson.build(
            vaultMeta = meta,
            records = listOf(record),
            deviceName = "KB \"A\"\n\\B",
            exportedAt = "2026-12-26T13:14:15Z",
            vaultRevision = max,
            base64 = base64
        )
        assertEquals(
            listOf(
                "format", "version", "vault_revision", "exported_at", "device",
                "vault_meta", "records", "name", "nonce", "ciphertext", "tag", "raw_record"
            ),
            Regex("\"([a-z_]+)\":").findAll(json).map { it.groupValues[1] }.toList()
        )
        assertTrue(json.contains("\"format\": \"esp32_keyboard_password_backup\""))
        assertTrue(json.contains("\"version\": 3,"))
        assertTrue(json.contains("\"vault_revision\": 18446744073709551615,"))
        assertTrue(json.contains("\"exported_at\": \"2026-12-26T13:14:15Z\""))

        val parsed = PasswordBackupParser.parse(json)
        assertEquals(3, parsed.schemaVersion)
        assertEquals(max, parsed.sourceRevision)
        assertFalse(parsed.isLegacy)
        assertEquals(emptyList<String>(), parsed.warnings)
        assertEquals("2026-12-26T13:14:15Z", parsed.exportedAt)
        assertEquals("KB \"A\"\n\\B", parsed.deviceName)
        assertEquals(1, parsed.recordCount)
        assertArrayEquals(metaBytes, parsed.meta.raw)
        assertEquals(1, parsed.records.size)
        assertArrayEquals(nonce, parsed.records[0].nonce)
        assertArrayEquals(ciphertext, parsed.records[0].ciphertext)
        assertArrayEquals(tag, parsed.records[0].tag)
        assertArrayEquals(recordBytes, parsed.records[0].rawRecord)
        assertEquals("a\"b\\c", parsed.records[0].name)

        val preview = PasswordBackupParser.preview(json)
        assertEquals(parsed.preview, preview)
        assertEquals(3, preview.schemaVersion)
        assertEquals(max, preview.sourceRevision)
        assertFalse(preview.isLegacy)
        assertEquals(1, preview.recordCount)
        assertEquals(parsed.exportedAt, preview.exportedAt)
        assertEquals(parsed.deviceName, preview.deviceName)
        assertFalse(preview.toString().contains("a\"b\\c"))
    }

    @Test
    fun legacyV2IsAcceptedWithNullSourceRevisionAndWarnings() {
        val json = validV2()
        val parsed = PasswordBackupParser.parse(json)
        assertEquals(2, parsed.schemaVersion)
        assertNull(parsed.sourceRevision)
        assertTrue(parsed.isLegacy)
        assertTrue(parsed.warnings.isNotEmpty())
        assertEquals(1, parsed.recordCount)
        assertTrue(parsed.preview.isLegacy)
        assertNull(parsed.preview.sourceRevision)
        assertArrayEquals(buildValidMeta().raw, parsed.meta.raw)
        assertArrayEquals(buildValidRecord("Alpha").rawRecord, parsed.records[0].rawRecord)
        assertFalse(json.contains("vault_revision"))
        // Exported timestamp is display metadata only, never a revision.
        assertEquals(0UL, PasswordBackupJson.build(
            buildValidMeta(),
            emptyList(),
            "Keyboard",
            "9999-12-31T23:59:59Z",
            0UL,
            base64
        ).let { PasswordBackupParser.parse(it).sourceRevision })
    }

    @Test
    fun revisionPresenceAndVersionStrictness() {
        val v3 = validV3(revision = 5UL)
        assertRejects(
            replaceFirst(v3, "  \"vault_revision\": 5,\n", ""),
            "v3 missing revision"
        )
        val v2 = validV2()
        assertRejects(
            replaceFirst(
                v2,
                "  \"version\": 2,\n",
                "  \"version\": 2,\n  \"vault_revision\": 5,\n"
            ),
            "v2 with revision"
        )
        val malformedRevisions = listOf(
            "\"5\"",
            "-1",
            "01",
            "00",
            "5.0",
            "5e0",
            "18446744073709551616",
            "-18446744073709551615",
            "true",
            "null"
        )
        for (value in malformedRevisions) {
            assertRejects(
                replaceFirst(v3, "\"vault_revision\": 5", "\"vault_revision\": $value"),
                "revision=$value"
            )
        }
        for (version in listOf("1", "4", "\"3\"", "3.0", "-3")) {
            assertRejects(
                replaceFirst(v3, "\"version\": 3", "\"version\": $version"),
                "version=$version"
            )
        }
        // Revision zero and max boundaries are valid numbers.
        assertEquals(
            0UL,
            PasswordBackupParser.parse(validV3(revision = 0UL)).sourceRevision
        )
        assertEquals(
            ULong.MAX_VALUE,
            PasswordBackupParser.parse(validV3(revision = ULong.MAX_VALUE)).sourceRevision
        )
    }

    @Test
    fun formatKeysDuplicateAndTrailingDataAreRejected() {
        val v3 = validV3()
        assertRejects(
            replaceFirst(v3, "\"format\": \"esp32_keyboard_password_backup\"", "\"format\": \"other\""),
            "unknown format"
        )
        assertRejects(
            replaceFirst(v3, "  \"format\": \"esp32_keyboard_password_backup\",\n", ""),
            "missing format"
        )
        assertRejects(
            replaceFirst(v3, "  \"device\": \"Keyboard\",\n", ""),
            "missing device"
        )
        assertRejects(
            replaceFirst(v3, "  \"device\": \"Keyboard\",\n", "  \"device\": \"Keyboard\",\n  \"extra\": 1,\n"),
            "unknown key"
        )
        assertRejects(
            replaceFirst(
                v3,
                "  \"format\": \"esp32_keyboard_password_backup\",\n",
                "  \"format\": \"esp32_keyboard_password_backup\",\n" +
                    "  \"format\": \"esp32_keyboard_password_backup\",\n"
            ),
            "duplicate top key"
        )
        assertRejects(
            replaceFirst(
                v3,
                "      \"name\": \"Alpha\",\n",
                "      \"name\": \"Alpha\",\n      \"name\": \"Alpha\",\n"
            ),
            "duplicate record key"
        )
        assertRejects(
            replaceFirst(
                v3,
                "      \"tag\": \"",
                "      \"tag_extra\": \"x\",\n      \"tag\": \""
            ),
            "extra record key"
        )
        assertRejects(replaceFirst(v3, "\"device\": \"Keyboard\"", "\"device\": 5"), "wrong type")
        assertRejects(v3 + "\n{}", "trailing data")
        assertRejects(v3.dropLast(3), "truncated")
        assertRejects(v3.dropLast(v3.length - 20), "truncated early")
        assertRejects("[]", "root not object")
        assertRejects("", "empty")
        assertRejects("not json", "not json")
        // Extra trailing whitespace is valid JSON, but excess bytes are not.
        PasswordBackupParser.parse(v3 + "\n")
        assertRejects(v3 + " ".repeat(PasswordBackupJson.MAX_JSON_BYTES), "oversize")
    }

    @Test
    fun metaAndBase64Strictness() {
        val v3 = validV3()
        val oldMeta = b64(buildValidMeta().raw)
        assertRejects(
            replaceFirst(v3, oldMeta, b64(ByteArray(83))),
            "meta 83 bytes"
        )
        assertRejects(
            replaceFirst(v3, oldMeta, b64(ByteArray(85))),
            "meta 85 bytes"
        )
        assertRejects(
            replaceFirst(v3, oldMeta, b64(ByteArray(84))),
            "meta invalid content"
        )
        assertRejects(
            replaceFirst(v3, oldMeta, "%%%notbase64%%%"),
            "meta invalid base64"
        )
        val oldTag = b64(buildValidRecord("Alpha").tag)
        assertTrue(oldTag.endsWith("=="))
        assertRejects(
            replaceFirst(v3, oldTag, oldTag.trimEnd('=')),
            "unpadded base64"
        )
        val plusSlash = b64(ByteArray(16) { 0xFB.toByte() })
        assertTrue(plusSlash.contains('+') && plusSlash.contains('/'))
        assertRejects(
            replaceFirst(v3, oldTag, plusSlash.replace('+', '-').replace('/', '_')),
            "url-safe base64"
        )
        // Non-canonical trailing bits in tag base64 must be rejected.
        val nonCanonical = "AAAAAAAAAAAAAAAAAAAAAB=="
        assertTrue(nonCanonical != oldTag)
        assertRejects(
            replaceFirst(v3, oldTag, nonCanonical),
            "non-canonical base64"
        )
        // Meta wrong type.
        assertRejects(
            replaceFirst(v3, "\"vault_meta\": \"$oldMeta\"", "\"vault_meta\": 5"),
            "meta wrong type"
        )
    }

    @Test
    fun recordCountLimitAndBuilderRecordLimit() {
        val json255 = withRecordCount(validV3(), 255)
        assertEquals(255, PasswordBackupParser.parse(json255).recordCount)
        assertRejects(withRecordCount(validV3(), 256), "256 records")

        assertBuilderRejects(
            records = List(256) { buildValidRecord("Alpha") },
            label = "builder 256 records"
        )
    }

    @Test
    fun recordNamesUseVaultRules() {
        val v3 = validV3()
        val invalidNames = listOf(
            "",
            " ",
            "   ",
            " Alpha",
            "Alpha ",
            "meta",
            "Meta",
            "META",
            "abcdefghijklmnop",
            "bad\u0001name",
            "caf\u00E9",
            "钥匙"
        )
        for (name in invalidNames) {
            val escaped = PasswordBackupJson.escape(name)
            assertRejects(
                replaceFirst(v3, "\"name\": \"Alpha\"", "\"name\": \"$escaped\""),
                "name='$name'"
            )
        }
        // Non-string name and wrong raw name are rejected too.
        assertRejects(
            replaceFirst(v3, "\"name\": \"Alpha\"", "\"name\": 5"),
            "name wrong type"
        )
        val betaRaw = buildRecordBytes(name = "Beta")
        assertRejects(
            replaceFirst(v3, b64(buildValidRecord("Alpha").rawRecord), b64(betaRaw)),
            "raw name mismatch"
        )
    }

    @Test
    fun rawRecordBoundsAndFieldConsistencyAreStrict() {
        val v3 = validV3()
        val record = buildValidRecord("Alpha")
        val rawB64 = b64(record.rawRecord)
        val nonceB64 = b64(record.nonce)
        val cipherB64 = b64(record.ciphertext)
        val tagB64 = b64(record.tag)

        for (size in listOf(40, 112)) {
            assertRejects(
                replaceFirst(v3, rawB64, b64(ByteArray(size))),
                "raw size=$size"
            )
        }
        assertRejects(
            replaceFirst(v3, nonceB64, b64(ByteArray(11))),
            "nonce 11"
        )
        assertRejects(
            replaceFirst(v3, nonceB64, b64(ByteArray(12) { 9 })),
            "nonce mismatch"
        )
        assertRejects(
            replaceFirst(v3, tagB64, b64(ByteArray(15))),
            "tag 15"
        )
        assertRejects(
            replaceFirst(v3, tagB64, b64(ByteArray(16) { 9 })),
            "tag mismatch"
        )
        assertRejects(
            replaceFirst(v3, cipherB64, b64(ByteArray(7))),
            "ciphertext 7"
        )
        assertRejects(
            replaceFirst(v3, cipherB64, b64(ByteArray(65))),
            "ciphertext 65"
        )
        assertRejects(
            replaceFirst(v3, cipherB64, b64(ByteArray(8) { 9 })),
            "ciphertext mismatch"
        )
        assertRejects(
            replaceFirst(v3, cipherB64, "%%%"),
            "ciphertext invalid base64"
        )
        // Raw record with legacy version/magic is rejected by the raw parser.
        assertRejects(
            replaceFirst(v3, rawB64, b64(buildRecordBytes(name = "Alpha", version = 2))),
            "raw version 2"
        )
        assertRejects(
            replaceFirst(v3, rawB64, b64(buildRecordBytes(name = "Alpha", magic = "PX"))),
            "raw bad magic"
        )
        // Missing/extra record fields.
        assertRejects(
            replaceFirst(v3, "      \"raw_record\": \"$rawB64\"\n", "      \"raw_record\": \"$rawB64\",\n      \"extra\": \"x\"\n"),
            "record extra field"
        )
        assertRejects(
            replaceFirst(v3, "      \"raw_record\": \"$rawB64\"\n", "      \"raw_record\": \"$rawB64\",\n      \"id\": 1\n"),
            "record id field"
        )
    }

    @Test
    fun builderSharedValidationAndKeySet() {
        assertBuilderRejects(
            meta = VaultMeta(
                raw = ByteArray(83),
                formatVersion = 1,
                iterations = 1000L,
                salt = ByteArray(16),
                wrappedKeyNonce = ByteArray(12),
                wrappedKey = ByteArray(32),
                tag = ByteArray(16)
            ),
            label = "meta length"
        )
        val validRaw = buildRecordBytes(name = "Alpha")
        val parsed = VaultRecordParser.parse(validRaw)
        assertBuilderRejects(
            records = listOf(parsed.copy(name = "Beta")),
            label = "record name mismatch"
        )
        assertBuilderRejects(
            records = listOf(parsed.copy(ciphertext = ByteArray(8) { 9 })),
            label = "record ciphertext mismatch"
        )
        val json = validV3()
        val keys = Regex("\"([a-zA-Z_]+)\":").findAll(json).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf(
                "format", "version", "vault_revision", "exported_at", "device",
                "vault_meta", "records", "name", "nonce", "ciphertext", "tag", "raw_record"
            ),
            keys
        )
        for (forbidden in listOf("id", "password", "plaintext", "secret", "local_password", "kek", "decrypt")) {
            assertFalse("forbidden key $forbidden", keys.contains(forbidden))
        }
        val parsedBackup = PasswordBackupParser.parse(json)
        assertNotNull(parsedBackup.meta)
        assertNotNull(parsedBackup.records)
    }
}
