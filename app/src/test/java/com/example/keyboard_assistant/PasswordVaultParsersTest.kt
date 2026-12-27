// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordVaultParsersTest {

    @Test
    fun metaValidAtIterationBounds() {
        for (iterations in listOf(1000L, 1_000_000L)) {
            val raw = buildMetaBytes(iterations = iterations)
            val meta = VaultMetaParser.parse(raw)
            assertEquals(1, meta.formatVersion)
            assertEquals(iterations, meta.iterations)
            assertArrayEquals(raw, meta.raw)
            assertArrayEquals(raw.copyOfRange(8, 24), meta.salt)
            assertArrayEquals(raw.copyOfRange(24, 36), meta.wrappedKeyNonce)
            assertArrayEquals(raw.copyOfRange(36, 68), meta.wrappedKey)
            assertArrayEquals(raw.copyOfRange(68, 84), meta.tag)
        }
    }

    @Test
    fun metaRejectsCorruptFields() {
        assertThrows(VaultFormatException::class.java) {
            VaultMetaParser.parse(buildMetaBytes(magic = "PX"))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultMetaParser.parse(buildMetaBytes(version = 2))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultMetaParser.parse(buildMetaBytes(reserved = 1))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultMetaParser.parse(buildMetaBytes(iterations = 999L))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultMetaParser.parse(buildMetaBytes(iterations = 1_000_001L))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultMetaParser.parse(ByteArray(83))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultMetaParser.parse(ByteArray(85))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultMetaParser.parse(ByteArray(0))
        }
    }

    @Test
    fun recordValidMinAndMaxSizesWithoutId() {
        val minBytes = buildRecordBytes(
            name = "a",
            ciphertext = ByteArray(8) { 1 }
        )
        assertEquals(41, minBytes.size)
        assertEquals(PasswordVaultLimits.RECORD_MIN_LENGTH, minBytes.size)
        val minRecord = VaultRecordParser.parse(minBytes)
        assertEquals("a", minRecord.name)
        assertEquals(12, minRecord.nonce.size)
        assertEquals(8, minRecord.ciphertext.size)
        assertEquals(16, minRecord.tag.size)
        assertArrayEquals(minBytes, minRecord.rawRecord)

        val maxName = "N".repeat(15)
        val maxBytes = buildRecordBytes(
            name = maxName,
            ciphertext = ByteArray(64) { 2 }
        )
        assertEquals(111, maxBytes.size)
        assertEquals(PasswordVaultLimits.RECORD_MAX_LENGTH, maxBytes.size)
        val maxRecord = VaultRecordParser.parse(maxBytes)
        assertEquals(maxName, maxRecord.name)
        assertEquals(12, maxRecord.nonce.size)
        assertEquals(64, maxRecord.ciphertext.size)
        assertEquals(16, maxRecord.tag.size)
        assertArrayEquals(maxBytes, maxRecord.rawRecord)
    }

    @Test
    fun recordValidNamesPreserveCaseAndInternalSpaces() {
        for (name in listOf("a", "A".repeat(15), "Wifi Key", "My  Key", "MiXeD", "a b~")) {
            val raw = buildRecordBytes(name = name)
            val record = VaultRecordParser.parse(raw)
            assertEquals(name, record.name)
            assertArrayEquals(raw, record.rawRecord)
        }
    }

    @Test
    fun recordRejectsLegacyV2AndOtherVersions() {
        val legacy = buildLegacyV2Blob(name = "Wifi")
        val legacyError = assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(legacy)
        }
        assertTrue(legacyError.message!!.contains("version"))

        for (version in listOf(0, 1, 2, 4, 255)) {
            val error = assertThrows(VaultFormatException::class.java) {
                VaultRecordParser.parse(buildRecordBytes(name = "Wifi", version = version))
            }
            assertTrue("version=$version", error.message!!.contains("version"))
        }
    }

    @Test
    fun recordRejectsMalformedBlobs() {
        // Wrong magic.
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(magic = "PX"))
        }
        // Name length 0 and > 15.
        val zeroName = buildRecordBytes().also { it[3] = 0 }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(zeroName)
        }
        val longName = buildRecordBytes(name = "N".repeat(16))
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(longName)
        }
        // Non-printable and non-ASCII name bytes (0x1F, 0x7F, 0x80).
        for (badByte in listOf(0x1F, 0x7F, 0x80)) {
            val badName = buildRecordBytes(name = "Ab").also { it[4] = badByte.toByte() }
            assertThrows(VaultFormatException::class.java) {
                VaultRecordParser.parse(badName)
            }
        }
        // Untrimmed names, whitespace-only names and reserved meta variants.
        for (badName in listOf(
            " a", "a ", "  a  ", " ", "meta", "Meta", "META", "mEtA", " meta", "meta "
        )) {
            assertThrows("name='$badName'", VaultFormatException::class.java) {
                VaultRecordParser.parse(buildRecordBytes(name = badName))
            }
        }
        // Ciphertext below 8 and above 64 bytes by total-length bounds.
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(ciphertext = ByteArray(7)))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(ciphertext = ByteArray(65)))
        }
        // Truncated record (also drops below the minimum size).
        val validMin = buildRecordBytes()
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(validMin.copyOf(validMin.size - 1))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(ByteArray(0))
        }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(ByteArray(40))
        }
        // Trailing byte past the maximum size.
        val maxRecord = buildRecordBytes(
            name = "N".repeat(15),
            ciphertext = ByteArray(64) { 2 }
        )
        val trailing = maxRecord + byteArrayOf(0)
        assertEquals(112, trailing.size)
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(trailing)
        }
    }

    @Test
    fun recordSlicesMatchBlobLayout() {
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val ciphertext = ByteArray(10) { (it + 100).toByte() }
        val tag = ByteArray(16) { (it + 200).toByte() }
        val raw = buildRecordBytes(name = "Hello", nonce = nonce, ciphertext = ciphertext, tag = tag)
        val record = VaultRecordParser.parse(raw)
        assertArrayEquals(nonce, record.nonce)
        assertArrayEquals(ciphertext, record.ciphertext)
        assertArrayEquals(tag, record.tag)
        assertTrue(record.rawRecord.contentEquals(raw))
        assertEquals(record, VaultRecordParser.parse(raw.copyOf()))
        assertEquals(record.hashCode(), VaultRecordParser.parse(raw.copyOf()).hashCode())
    }
}
