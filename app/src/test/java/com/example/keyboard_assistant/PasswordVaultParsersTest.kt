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
    fun indexAllZeroIsEmpty() {
        assertEquals(emptyList<Int>(), VaultIndexParser.parse(ByteArray(13)))
    }

    @Test
    fun indexReadsIdBoundaries() {
        val ids = VaultIndexParser.parse(buildIndexBytes(1, 8, 9, 99))
        assertEquals(listOf(1, 8, 9, 99), ids)
    }

    @Test
    fun indexId99UsesByte12Bit2AndHigherBitsAreIgnored() {
        val bytes = ByteArray(13)
        bytes[12] = 0b1111_1000.toByte()
        assertEquals(emptyList<Int>(), VaultIndexParser.parse(bytes))

        bytes[12] = 0b0000_0100.toByte()
        assertEquals(listOf(99), VaultIndexParser.parse(bytes))

        bytes[12] = 0b1111_1100.toByte()
        assertEquals(listOf(99), VaultIndexParser.parse(bytes))
    }

    @Test
    fun indexRejectsWrongLength() {
        for (size in listOf(0, 1, 12, 14, 26)) {
            assertThrows(VaultFormatException::class.java) {
                VaultIndexParser.parse(ByteArray(size))
            }
        }
    }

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
    fun recordValidMinAndMaxSizes() {
        val minBytes = buildRecordBytes(
            id = 1,
            name = "a",
            ciphertext = ByteArray(8) { 1 }
        )
        assertEquals(42, minBytes.size)
        val minRecord = VaultRecordParser.parse(minBytes, 1)
        assertEquals(1, minRecord.id)
        assertEquals("a", minRecord.name)
        assertEquals(8, minRecord.ciphertext.size)
        assertEquals(24, minRecord.encryptedPayloadSize)
        assertArrayEquals(minBytes, minRecord.rawRecord)

        val maxName = "N".repeat(24)
        val maxBytes = buildRecordBytes(
            id = 99,
            name = maxName,
            ciphertext = ByteArray(64) { 2 }
        )
        assertEquals(121, maxBytes.size)
        val maxRecord = VaultRecordParser.parse(maxBytes, 99)
        assertEquals(99, maxRecord.id)
        assertEquals(maxName, maxRecord.name)
        assertEquals(12, maxRecord.nonce.size)
        assertEquals(64, maxRecord.ciphertext.size)
        assertEquals(16, maxRecord.tag.size)
        assertArrayEquals(maxBytes, maxRecord.rawRecord)
    }

    @Test
    fun recordRejectsMalformedBlobs() {
        // Wrong magic/version.
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(magic = "PX"), 1)
        }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(version = 1), 1)
        }
        // ID mismatch.
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(id = 2), 1)
        }
        // Invalid record ids.
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(id = 0), 0)
        }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(id = 100), 100)
        }
        // Name length 0 and > 24.
        val zeroName = buildRecordBytes().also { it[4] = 0 }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(zeroName, 1)
        }
        val longName = buildRecordBytes().also { it[4] = 25 }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(longName, 1)
        }
        // Non-printable name bytes (0x1F and 0x7F).
        for (badByte in listOf(0x1F, 0x7F)) {
            val badName = buildRecordBytes(name = "Ab").also { it[5] = badByte.toByte() }
            assertThrows(VaultFormatException::class.java) {
                VaultRecordParser.parse(badName, 1)
            }
        }
        // Ciphertext below 8 and above 64 (forced via total length).
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(ciphertext = ByteArray(7)), 1)
        }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(buildRecordBytes(ciphertext = ByteArray(65)), 1)
        }
        // Truncation of an otherwise valid record.
        val validMin = buildRecordBytes()
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(validMin.copyOf(validMin.size - 1), 1)
        }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(ByteArray(0), 1)
        }
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(ByteArray(41), 1)
        }
        // Trailing byte past the maximum size.
        val maxRecord = buildRecordBytes(
            id = 99,
            name = "N".repeat(24),
            ciphertext = ByteArray(64) { 2 }
        )
        val trailing = maxRecord + byteArrayOf(0)
        assertEquals(122, trailing.size)
        assertThrows(VaultFormatException::class.java) {
            VaultRecordParser.parse(trailing, 99)
        }
    }

    @Test
    fun recordSlicesMatchBlobLayout() {
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val ciphertext = ByteArray(10) { (it + 100).toByte() }
        val tag = ByteArray(16) { (it + 200).toByte() }
        val raw = buildRecordBytes(id = 7, name = "Hello", nonce = nonce, ciphertext = ciphertext, tag = tag)
        val record = VaultRecordParser.parse(raw, 7)
        assertArrayEquals(nonce, record.nonce)
        assertArrayEquals(ciphertext, record.ciphertext)
        assertArrayEquals(tag, record.tag)
        assertTrue(record.rawRecord.contentEquals(raw))
    }
}
