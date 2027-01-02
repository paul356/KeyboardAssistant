// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PasswordBackupSelectCodecTest {

    @Test
    fun kind0AndKind1EncodeFourByteFramesWithLittleEndianOffset() {
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 0),
            PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_META, 0)
        )
        assertArrayEquals(
            byteArrayOf(1, 0, 0, 0),
            PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_NAME_LIST, 0)
        )
        assertArrayEquals(
            byteArrayOf(0, 0xFF.toByte(), 0xFF.toByte(), 0),
            PasswordBackupSelectCodec.encode(
                PasswordBackupSelectCodec.KIND_META,
                0xFFFF
            )
        )
        assertArrayEquals(
            byteArrayOf(1, 2, 1, 0),
            PasswordBackupSelectCodec.encode(
                PasswordBackupSelectCodec.KIND_NAME_LIST,
                0x0102,
                ""
            )
        )
        assertArrayEquals(
            byteArrayOf(0, 2, 1, 0),
            PasswordBackupSelectCodec.encode(
                PasswordBackupSelectCodec.KIND_META,
                0x0102,
                null
            )
        )
    }

    @Test
    fun kind2EncodesExactNameLengthAndAsciiBytes() {
        assertArrayEquals(
            byteArrayOf(2, 0, 0, 4, 'W'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 'i'.code.toByte()),
            PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_RECORD, 0, "Wifi")
        )
        assertArrayEquals(
            byteArrayOf(2, 2, 1, 6) + "My Key".toByteArray(Charsets.US_ASCII),
            PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_RECORD, 0x0102, "My Key")
        )

        val one = PasswordBackupSelectCodec.encode(
            PasswordBackupSelectCodec.KIND_RECORD,
            0,
            "a"
        )
        assertEquals(5, one.size)
        assertEquals(byteArrayOf(2, 0, 0, 1, 'a'.code.toByte()).toList(), one.toList())

        val fifteen = "N".repeat(15)
        val max = PasswordBackupSelectCodec.encode(
            PasswordBackupSelectCodec.KIND_RECORD,
            0xFFFF,
            fifteen
        )
        assertEquals(PasswordBackupSelectCodec.MAX_FRAME_LENGTH, max.size)
        assertEquals(19, max.size)
        assertEquals(2, max[0].toInt())
        assertEquals(0xFF, max[1].toInt() and 0xFF)
        assertEquals(0xFF, max[2].toInt() and 0xFF)
        assertEquals(15, max[3].toInt())
        assertEquals(fifteen, String(max.copyOfRange(4, 19), Charsets.US_ASCII))
    }

    @Test
    fun offsetBoundsAreZeroThrough65535() {
        for (offset in listOf(0, 1, 0x0102, 0xFFFE, 0xFFFF)) {
            for (kind in listOf(
                PasswordBackupSelectCodec.KIND_META,
                PasswordBackupSelectCodec.KIND_NAME_LIST
            )) {
                val frame = PasswordBackupSelectCodec.encode(kind, offset, null)
                assertEquals(kind, frame[0].toInt())
                assertEquals(offset and 0xFF, frame[1].toInt() and 0xFF)
                assertEquals((offset shr 8) and 0xFF, frame[2].toInt() and 0xFF)
            }
        }
        for (invalid in listOf(-1, 0x10000, 0x1FFFF, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_META, invalid, null)
            }
            assertThrows(IllegalArgumentException::class.java) {
                PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_RECORD, invalid, "a")
            }
        }
    }

    @Test
    fun kind3RevisionEncodesFourByteFrameWithoutName() {
        assertArrayEquals(
            byteArrayOf(3, 0, 0, 0),
            PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_REVISION, 0)
        )
        assertArrayEquals(
            byteArrayOf(3, 0xFF.toByte(), 0xFF.toByte(), 0),
            PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_REVISION, 0xFFFF)
        )
        assertArrayEquals(
            PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_REVISION, 0),
            PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_REVISION, 0, "")
        )
        for (name in listOf("a", "Wifi", " ")) {
            assertThrows("name='$name'", IllegalArgumentException::class.java) {
                PasswordBackupSelectCodec.encode(PasswordBackupSelectCodec.KIND_REVISION, 0, name)
            }
        }
    }

    @Test
    fun invalidKindsAreRejected() {
        for (kind in listOf(-1, -100, 4, 5, 99)) {
            assertThrows("kind=$kind", IllegalArgumentException::class.java) {
                PasswordBackupSelectCodec.encode(kind, 0, null)
            }
        }
    }

    @Test
    fun kind0AndKind1RejectNonEmptyNames() {
        for (kind in listOf(
            PasswordBackupSelectCodec.KIND_META,
            PasswordBackupSelectCodec.KIND_NAME_LIST
        )) {
            for (name in listOf("a", "Wifi", " ", "  a  ")) {
                assertThrows("kind=$kind name='$name'", IllegalArgumentException::class.java) {
                    PasswordBackupSelectCodec.encode(kind, 0, name)
                }
            }
            // Null and empty are accepted and encode the same four-byte frame.
            assertArrayEquals(
                PasswordBackupSelectCodec.encode(kind, 0, null),
                PasswordBackupSelectCodec.encode(kind, 0, "")
            )
        }
    }

    @Test
    fun kind2RejectsMissingEmptyAndInvalidNames() {
        val invalidNames = listOf(
            null,
            "",
            " ",
            "  ",
            " a",
            "a ",
            " a ",
            "My Key ", // outer space
            "N".repeat(16),
            "N".repeat(100),
            "a\u0000b",
            "a\u001Fb",
            "a\tb",
            "a\nb",
            "a\u007Fb",
            "caf\u00E9",
            "钥匙",
            "\uD800",
            "meta",
            "Meta",
            "META",
            "mEtA",
            " meta",
            "meta "
        )
        for (name in invalidNames) {
            assertThrows(
                "name=${name?.let { "'$it'" } ?: "null"}",
                IllegalArgumentException::class.java
            ) {
                PasswordBackupSelectCodec.encode(
                    PasswordBackupSelectCodec.KIND_RECORD,
                    0,
                    name
                )
            }
        }
    }

    @Test
    fun kind2AcceptsBoundaryAndInternalSpaceNames() {
        for (name in listOf("a", "1", "~", "A".repeat(15), "a b", " My  Key ".trim(), "meta1", "metadata")) {
            val frame = PasswordBackupSelectCodec.encode(
                PasswordBackupSelectCodec.KIND_RECORD,
                0,
                name
            )
            assertEquals(4 + name.length, frame.size)
            assertEquals(name.length, frame[3].toInt())
            assertEquals(name, String(frame.copyOfRange(4, frame.size), Charsets.US_ASCII))
        }
    }
}
