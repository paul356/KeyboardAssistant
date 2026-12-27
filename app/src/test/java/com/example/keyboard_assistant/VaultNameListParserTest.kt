// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream

class VaultNameListParserTest {

    private fun entry(name: String): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        return byteArrayOf(nameBytes.size.toByte()) + nameBytes
    }

    private fun concatEntries(vararg names: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (name in names) out.write(entry(name))
        return out.toByteArray()
    }

    @Test
    fun emptyBlobParsesToEmptyListAndEncodesEmpty() {
        assertEquals(emptyList<String>(), VaultNameListParser.parse(ByteArray(0)))
        assertArrayEquals(ByteArray(0), VaultNameListParser.encode(emptyList()))
    }

    @Test
    fun parsesLengthPrefixedEntriesInCanonicalOrder() {
        val names = listOf("Alpha", "beta", "Gamma")
        val encoded = VaultNameListParser.encode(names)
        assertArrayEquals(concatEntries("Alpha", "beta", "Gamma"), encoded)
        assertEquals(names, VaultNameListParser.parse(encoded))
    }

    @Test
    fun internalSpacesAreSignificantForOrderingAndRoundTrip() {
        val names = listOf("a  b", "a b")
        val encoded = VaultNameListParser.encode(names)
        assertEquals(names, VaultNameListParser.parse(encoded))
        assertEquals(names, VaultNameListParser.parse(concatEntries("a  b", "a b")))
    }

    @Test
    fun oneAndFifteenByteNamesRoundTrip() {
        val names = listOf("a", "N".repeat(15))
        val encoded = VaultNameListParser.encode(names)
        assertEquals(1 + 1 + 1 + 15, encoded.size)
        assertEquals(names, VaultNameListParser.parse(encoded))
    }

    @Test
    fun rejectsMalformedEntries() {
        val malformed = listOf(
            byteArrayOf(0), // length 0
            byteArrayOf(3, 'a'.code.toByte(), 'b'.code.toByte()), // truncated
            byteArrayOf(16) + ByteArray(16) { 'a'.code.toByte() }, // length 16
            byteArrayOf(1, 0x1F), // control
            byteArrayOf(1, 0x7F), // DEL
            byteArrayOf(1, 0x80.toByte()), // non-ASCII
            concatEntries(" a"), // leading space
            concatEntries("a "), // trailing space
            concatEntries(" "), // whitespace-only
            concatEntries("meta"),
            concatEntries("Meta"),
            concatEntries("META"),
            concatEntries("mEtA")
        )
        for (bytes in malformed) {
            assertThrows(
                "bytes=${bytes.joinToString { (it.toInt() and 0xFF).toString(16) }}",
                VaultFormatException::class.java
            ) {
                VaultNameListParser.parse(bytes)
            }
        }
    }

    @Test
    fun rejectsUnsortedDuplicateAndExactDuplicateNames() {
        val invalid = listOf(
            concatEntries("Beta", "Alpha"),
            concatEntries("Alpha", "alpha"),
            concatEntries("Alpha", "Alpha"),
            concatEntries("a b", "a  b"),
            concatEntries("a", "A")
        )
        for (bytes in invalid) {
            assertThrows(VaultFormatException::class.java) {
                VaultNameListParser.parse(bytes)
            }
        }
    }

    @Test
    fun parsesMoreThanNinetyNineNames() {
        val names = (0 until 120).map { "key" + it.toString().padStart(3, '0') }
        val encoded = VaultNameListParser.encode(names)
        assertEquals(120 * (1 + 6), encoded.size)
        val parsed = VaultNameListParser.parse(encoded)
        assertEquals(120, parsed.size)
        assertEquals(names, parsed)
    }

    @Test
    fun rejectsOversizedBlobAndEntryCountWithoutTruncation() {
        assertThrows(VaultFormatException::class.java) {
            VaultNameListParser.parse(ByteArray(PasswordVaultLimits.NAME_LIST_MAX_LENGTH + 1))
        }

        val chars = ('0'..'9').toList() + ('a'..'z').toList()
        val names = ArrayList<String>()
        outer@ for (first in chars) {
            for (second in chars) {
                names.add("$first$second")
                if (names.size == PasswordVaultLimits.NAME_LIST_MAX_ENTRIES + 1) break@outer
            }
        }
        assertEquals(1025, names.size)
        val bytes = concatEntries(*names.toTypedArray())
        assertEquals(1025 * 3, bytes.size)

        assertThrows(VaultFormatException::class.java) {
            VaultNameListParser.parse(bytes)
        }
        assertThrows(VaultFormatException::class.java) {
            VaultNameListParser.encode(names)
        }
    }

    @Test
    fun encodeValidatesNamesAndOrdering() {
        for (names in listOf(
            listOf("Beta", "Alpha"),
            listOf("Alpha", "alpha"),
            listOf("meta"),
            listOf("N".repeat(16)),
            listOf(" a"),
            listOf("a ")
        )) {
            assertThrows("names=$names", VaultFormatException::class.java) {
                VaultNameListParser.encode(names)
            }
        }
    }
}
