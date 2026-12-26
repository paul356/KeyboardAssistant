// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordAdminResultTest {

    private fun resultBytes(
        opcode: Int,
        status: Int,
        lockout: Int = 0,
        version: Int = PasswordAdminLimits.PROTOCOL_VERSION,
        reserved3: Int = 0,
        reserved6: Int = 0,
        reserved7: Int = 0
    ): ByteArray = byteArrayOf(
        version.toByte(),
        opcode.toByte(),
        status.toByte(),
        reserved3.toByte(),
        (lockout and 0xFF).toByte(),
        ((lockout shr 8) and 0xFF).toByte(),
        reserved6.toByte(),
        reserved7.toByte()
    )

    @Test
    fun allTwelveStatusesParseWithEchoAndDistinctMessages() {
        val messages = mutableSetOf<String>()
        for (status in PasswordAdminStatus.entries) {
            val bytes = resultBytes(
                opcode = PasswordAdminOpcodes.UPDATE,
                status = status.code,
                lockout = if (status == PasswordAdminStatus.LOCKED) 60 else 0
            )
            val parsed = PasswordAdminResultParser.parse(bytes, PasswordAdminOpcodes.UPDATE)
            assertTrue("status=$status parsed=$parsed", parsed is PasswordAdminParseResult.Parsed)
            val result = (parsed as PasswordAdminParseResult.Parsed).result
            assertEquals(1, result.version)
            assertEquals(PasswordAdminOpcodes.UPDATE, result.opcode)
            assertEquals(status, result.status)
            assertEquals(if (status == PasswordAdminStatus.LOCKED) 60 else 0, result.lockoutRemainingSeconds)
            assertEquals(status == PasswordAdminStatus.OK, result.isOk)
            val message = PasswordAdminMessages.describe(result.status, result.lockoutRemainingSeconds)
            assertTrue("empty message for $status", message.isNotBlank())
            messages.add(message)
        }
        assertEquals(PasswordAdminStatus.entries.size, messages.size)

        assertEquals(
            "Incorrect local password",
            PasswordAdminMessages.describe(PasswordAdminStatus.BAD_AUTH)
        )
        val locked = PasswordAdminMessages.describe(PasswordAdminStatus.LOCKED, 60)
        assertTrue(locked.contains("locked"))
        assertTrue(locked.contains("60"))
        assertEquals(
            "Name already exists",
            PasswordAdminMessages.describe(PasswordAdminStatus.DUPLICATE_NAME)
        )
        assertTrue(PasswordAdminMessages.describe(PasswordAdminStatus.RESERVED_NAME).contains("meta"))
        assertTrue(PasswordAdminMessages.describe(PasswordAdminStatus.NOT_FOUND).contains("not found"))
        assertTrue(PasswordAdminMessages.describe(PasswordAdminStatus.BUSY).contains("busy"))
        assertTrue(PasswordAdminMessages.describe(PasswordAdminStatus.FULL).contains("full"))
        assertTrue(PasswordAdminMessages.describe(PasswordAdminStatus.NOT_INITIALIZED).contains("not initialized"))
        assertTrue(PasswordAdminMessages.describe(PasswordAdminStatus.ALREADY_INITIALIZED).contains("already initialized"))
        assertTrue(PasswordAdminMessages.describe(PasswordAdminStatus.INTERNAL).contains("internal"))
        assertTrue(PasswordAdminMessages.describe(PasswordAdminStatus.INVALID_ARGUMENT).contains("Invalid"))
    }

    @Test
    fun badAuthMessageIncludesNonzeroRemainingLockoutSeconds() {
        assertEquals("Incorrect local password", PasswordAdminMessages.describe(PasswordAdminStatus.BAD_AUTH))
        assertEquals(
            "Incorrect local password",
            PasswordAdminMessages.describe(PasswordAdminStatus.BAD_AUTH, 0)
        )
        for ((seconds, low, high) in listOf(
            Triple(1, 1, 0),
            Triple(60, 60, 0),
            Triple(255, 255, 0),
            Triple(256, 0, 1),
            Triple(65535, 255, 255)
        )) {
            val bytes = resultBytes(
                PasswordAdminOpcodes.UPDATE,
                PasswordAdminStatus.BAD_AUTH.code,
                lockout = seconds
            )
            assertEquals(low, bytes[4].toInt() and 0xFF)
            assertEquals(high, bytes[5].toInt() and 0xFF)
            val parsed = PasswordAdminResultParser.parse(bytes, PasswordAdminOpcodes.UPDATE)
            val result = (parsed as PasswordAdminParseResult.Parsed).result
            assertEquals(PasswordAdminStatus.BAD_AUTH, result.status)
            assertEquals(seconds, result.lockoutRemainingSeconds)
            val message = PasswordAdminMessages.describe(result.status, result.lockoutRemainingSeconds)
            assertTrue("seconds=$seconds message=$message", message.contains("Incorrect local password"))
            assertTrue("seconds=$seconds message=$message", message.contains(seconds.toString()))
            assertTrue("seconds=$seconds message=$message", message.contains("Try again"))
            assertNotEquals("Incorrect local password", message)
        }
    }

    @Test
    fun lockoutRemainingIsLittleEndianUint16() {
        for ((value, low, high) in listOf(
            Triple(0, 0, 0),
            Triple(1, 1, 0),
            Triple(60, 60, 0),
            Triple(255, 255, 0),
            Triple(256, 0, 1),
            Triple(65535, 255, 255)
        )) {
            val bytes = resultBytes(PasswordAdminOpcodes.ADD, PasswordAdminStatus.LOCKED.code, lockout = value)
            assertEquals(low, bytes[4].toInt() and 0xFF)
            assertEquals(high, bytes[5].toInt() and 0xFF)
            val parsed = PasswordAdminResultParser.parse(bytes, PasswordAdminOpcodes.ADD)
            assertEquals(
                value,
                (parsed as PasswordAdminParseResult.Parsed).result.lockoutRemainingSeconds
            )
        }
    }

    @Test
    fun rejectsInvalidLengthsVersionEchoReservedAndStatus() {
        val ok = resultBytes(PasswordAdminOpcodes.ADD, PasswordAdminStatus.OK.code, lockout = 5)
        for (bad in listOf(ByteArray(0), ByteArray(7), ByteArray(9), ok + byteArrayOf(0))) {
            assertTrue(PasswordAdminResultParser.parse(bad, PasswordAdminOpcodes.ADD) is PasswordAdminParseResult.Invalid)
        }
        // Wrong version.
        assertTrue(
            PasswordAdminResultParser.parse(
                resultBytes(PasswordAdminOpcodes.ADD, 0, version = 0),
                PasswordAdminOpcodes.ADD
            ) is PasswordAdminParseResult.Invalid
        )
        assertTrue(
            PasswordAdminResultParser.parse(
                resultBytes(PasswordAdminOpcodes.ADD, 0, version = 2),
                PasswordAdminOpcodes.ADD
            ) is PasswordAdminParseResult.Invalid
        )
        // Opcode echo mismatch.
        assertTrue(
            PasswordAdminResultParser.parse(
                resultBytes(PasswordAdminOpcodes.ADD, 0),
                PasswordAdminOpcodes.UPDATE
            ) is PasswordAdminParseResult.Invalid
        )
        // Unknown/unsupported statuses.
        for (status in listOf(12, 13, 255)) {
            assertTrue(
                "status=$status",
                PasswordAdminResultParser.parse(
                    resultBytes(PasswordAdminOpcodes.ADD, status),
                    PasswordAdminOpcodes.ADD
                ) is PasswordAdminParseResult.Invalid
            )
        }
        // Reserved bytes must be zero.
        for ((r3, r6, r7) in listOf(Triple(1, 0, 0), Triple(0, 1, 0), Triple(0, 0, 1))) {
            assertTrue(
                PasswordAdminResultParser.parse(
                    resultBytes(
                        PasswordAdminOpcodes.ADD,
                        PasswordAdminStatus.OK.code,
                        reserved3 = r3,
                        reserved6 = r6,
                        reserved7 = r7
                    ),
                    PasswordAdminOpcodes.ADD
                ) is PasswordAdminParseResult.Invalid
            )
        }
        // Unsupported expected opcode (including hypothetical INPUT=5).
        assertTrue(
            PasswordAdminResultParser.parse(
                resultBytes(5, PasswordAdminStatus.OK.code),
                5
            ) is PasswordAdminParseResult.Invalid
        )
    }

    @Test
    fun statusCodesMapBothWays() {
        for (status in PasswordAdminStatus.entries) {
            assertEquals(status, PasswordAdminStatus.fromCode(status.code))
        }
        assertNull(PasswordAdminStatus.fromCode(-1))
        assertNull(PasswordAdminStatus.fromCode(12))
        assertNull(PasswordAdminStatus.fromCode(255))
        assertNotNull(PasswordAdminStatus.fromCode(10))
    }
}
