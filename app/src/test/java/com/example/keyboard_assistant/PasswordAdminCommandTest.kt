// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PasswordAdminCommandTest {

    private fun ascii(value: String): ByteArray = value.toByteArray(Charsets.US_ASCII)

    private fun concat(vararg parts: ByteArray): ByteArray {
        var size = 0
        for (part in parts) size += part.size
        val out = ByteArray(size)
        var pos = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, pos, part.size)
            pos += part.size
        }
        return out
    }

    private fun header(vararg values: Int): ByteArray {
        require(values.size == PasswordAdminLimits.HEADER_LENGTH)
        return ByteArray(values.size) { values[it].toByte() }
    }

    private val local: ByteArray get() = ascii("loc12345") // 8 bytes

    @Test
    fun setupFrameExactBytes() {
        val request = PasswordAdminRequest.setup(local)
        val expected = concat(
            header(1, 1, 0, 0, 0, 0, 8, 0, 0, 0),
            local
        )
        assertArrayEquals(expected, PasswordAdminEncoder.encode(request))
        assertNull(PasswordAdminEncoder.validate(request))
        assertEquals(18, expected.size)
    }

    @Test
    fun addGenerateFrameExactBytesTrimsNameAndEncodesLengths() {
        val request = PasswordAdminRequest.addGenerate(
            localPassword = local,
            newName = "  My Key  ",
            charsetMask = PasswordCharsetBits.ALL,
            genLen = 16
        )
        val expected = concat(
            header(1, 2, 0, 0, 15, 16, 8, 0, 6, 0),
            local,
            ascii("My Key")
        )
        val frame = PasswordAdminEncoder.encode(request)
        assertArrayEquals(expected, frame)
        assertEquals(24, frame.size)

        // Default generated length constant is 16.
        assertEquals(16, PasswordGenerationRules.DEFAULT_LENGTH)
        assertEquals(PasswordAdminLimits.GEN_LEN_DEFAULT, PasswordGenerationRules.DEFAULT_LENGTH)
    }

    @Test
    fun addManualFrameExactBytes() {
        val secret = ascii("manualPass1")
        val request = PasswordAdminRequest.addManual(
            localPassword = local,
            newName = "Wifi",
            secret = secret
        )
        val expected = concat(
            header(1, 2, 0, 1, 0, 0, 8, 0, 4, 11),
            local,
            ascii("Wifi"),
            secret
        )
        assertArrayEquals(expected, PasswordAdminEncoder.encode(request))
    }

    @Test
    fun updateRenameOnlyFrameExactBytes() {
        val request = PasswordAdminRequest.updateRename(
            localPassword = local,
            targetName = " Old Name ",
            newName = "  New Key  "
        )
        val expected = concat(
            header(1, 3, PasswordAdminFlags.RENAME, 0, 0, 0, 8, 8, 7, 0),
            local,
            ascii("Old Name"),
            ascii("New Key")
        )
        assertArrayEquals(expected, PasswordAdminEncoder.encode(request))
    }

    @Test
    fun updateReplaceOnlyGenerateFrameExactBytes() {
        val request = PasswordAdminRequest.updateReplaceGenerate(
            localPassword = local,
            targetName = "Wifi",
            charsetMask = PasswordCharsetBits.UPPERCASE or PasswordCharsetBits.DIGITS,
            genLen = 20
        )
        val expected = concat(
            header(1, 3, PasswordAdminFlags.REPLACE_PASSWORD, 0, 5, 20, 8, 4, 0, 0),
            local,
            ascii("Wifi")
        )
        assertArrayEquals(expected, PasswordAdminEncoder.encode(request))
    }

    @Test
    fun updateReplaceOnlyManualFrameExactBytes() {
        val secret = ascii("replacement1")
        val request = PasswordAdminRequest.updateReplaceManual(
            localPassword = local,
            targetName = "Wifi",
            secret = secret
        )
        val expected = concat(
            header(1, 3, PasswordAdminFlags.REPLACE_PASSWORD, 1, 0, 0, 8, 4, 0, 12),
            local,
            ascii("Wifi"),
            secret
        )
        assertArrayEquals(expected, PasswordAdminEncoder.encode(request))
    }

    @Test
    fun updateRenameAndReplaceFramesExactBytes() {
        val genRequest = PasswordAdminRequest.updateRenameAndGenerate(
            localPassword = local,
            targetName = "Old",
            newName = "New",
            charsetMask = PasswordCharsetBits.LOWERCASE,
            genLen = 8
        )
        assertArrayEquals(
            concat(
                header(1, 3, 3, 0, 2, 8, 8, 3, 3, 0),
                local,
                ascii("Old"),
                ascii("New")
            ),
            PasswordAdminEncoder.encode(genRequest)
        )

        val secret = ascii("bothsecret")
        val manualRequest = PasswordAdminRequest.updateRenameAndManual(
            localPassword = local,
            targetName = "Old",
            newName = "New",
            secret = secret
        )
        assertArrayEquals(
            concat(
                header(1, 3, 3, 1, 0, 0, 8, 3, 3, 10),
                local,
                ascii("Old"),
                ascii("New"),
                secret
            ),
            PasswordAdminEncoder.encode(manualRequest)
        )
    }

    @Test
    fun deleteFrameExactBytes() {
        val request = PasswordAdminRequest.delete(
            localPassword = local,
            targetName = "  Old Name "
        )
        val expected = concat(
            header(1, 4, 0, 0, 0, 0, 8, 8, 0, 0),
            local,
            ascii("Old Name")
        )
        assertArrayEquals(expected, PasswordAdminEncoder.encode(request))
    }

    @Test
    fun generatedLengthBoundaries() {
        for (valid in listOf(8, 16, 64)) {
            val request = PasswordAdminRequest.addGenerate(local, "Name", 1, valid)
            assertNull("len=$valid", PasswordAdminEncoder.validate(request))
            val frame = PasswordAdminEncoder.encode(request)
            assertEquals(valid, frame[5].toInt() and 0xFF)
        }
        for (invalid in listOf(0, 7, 65, 255, -1)) {
            val request = PasswordAdminRequest.addGenerate(local, "Name", 1, invalid)
            assertEquals(
                "len=$invalid",
                PasswordAdminValidationError.INVALID_GENERATION_LENGTH,
                PasswordAdminEncoder.validate(request)
            )
        }
        // UPDATE replace-generate uses the same bounds.
        for (invalid in listOf(0, 7, 65)) {
            assertEquals(
                PasswordAdminValidationError.INVALID_GENERATION_LENGTH,
                PasswordAdminEncoder.validate(
                    PasswordAdminRequest.updateReplaceGenerate(local, "Old", 15, invalid)
                )
            )
        }
    }

    @Test
    fun charsetMaskBoundariesAndManualZeroRequirement() {
        for (mask in 1..15) {
            assertNull(
                "mask=$mask",
                PasswordAdminEncoder.validate(
                    PasswordAdminRequest.addGenerate(local, "Name", mask, 8)
                )
            )
        }
        for (invalid in listOf(0, 16, 17, 31, -1)) {
            assertEquals(
                "mask=$invalid",
                PasswordAdminValidationError.INVALID_CHARSET_MASK,
                PasswordAdminEncoder.validate(
                    PasswordAdminRequest.addGenerate(local, "Name", invalid, 8)
                )
            )
        }
        // Manual mode requires mask=0 and gen_len=0.
        assertEquals(
            PasswordAdminValidationError.INVALID_CHARSET_MASK,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest(
                    opcode = PasswordAdminOpcodes.ADD,
                    mode = PasswordAdminLimits.MODE_MANUAL,
                    charsetMask = 1,
                    localPassword = local,
                    newName = "Name",
                    secret = ascii("manualPass1")
                )
            )
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_GENERATION_LENGTH,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest(
                    opcode = PasswordAdminOpcodes.ADD,
                    mode = PasswordAdminLimits.MODE_MANUAL,
                    genLen = 16,
                    localPassword = local,
                    newName = "Name",
                    secret = ascii("manualPass1")
                )
            )
        )
        // Generate mode requires an empty secret.
        assertEquals(
            PasswordAdminValidationError.UNEXPECTED_FIELD,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.addGenerate(local, "Name", 15, 16).copy(
                    secret = ascii("manualPass1")
                )
            )
        )
    }

    @Test
    fun localPasswordAndManualSecretBoundariesAndCharacters() {
        fun requestWithLocal(bytes: ByteArray) = PasswordAdminRequest.setup(bytes)
        for (length in listOf(8, 64)) {
            assertNull(PasswordAdminEncoder.validate(requestWithLocal(ByteArray(length) { 'L'.code.toByte() })))
        }
        for (bad in listOf(
            ByteArray(0),
            ByteArray(7) { 'L'.code.toByte() },
            ByteArray(65) { 'L'.code.toByte() },
            ascii("loc 1234"), // space
            ascii("loc\u001F123"), // control
            ascii("loc1234\u007F"), // DEL
            byteArrayOf('L'.code.toByte(), 0, 'L'.code.toByte(), 'L'.code.toByte(), 'L'.code.toByte(), 'L'.code.toByte(), 'L'.code.toByte(), 'L'.code.toByte()),
            "L\u00E9LLLLLL".toByteArray(Charsets.UTF_8)
        )) {
            assertEquals(
                "local=${bad.joinToString(",") { (it.toInt() and 0xFF).toString(16) }}",
                PasswordAdminValidationError.INVALID_LOCAL_PASSWORD,
                PasswordAdminEncoder.validate(requestWithLocal(bad))
            )
        }

        fun manualRequest(secret: ByteArray) = PasswordAdminRequest.addManual(local, "Name", secret)
        for (length in listOf(8, 64)) {
            assertNull(
                PasswordAdminEncoder.validate(manualRequest(ByteArray(length) { 'S'.code.toByte() }))
            )
        }
        for (bad in listOf(
            ByteArray(0),
            ByteArray(7) { 'S'.code.toByte() },
            ByteArray(65) { 'S'.code.toByte() },
            ascii("man ual1"),
            ascii("man\u001Fual1"),
            ascii("manual1\u007F"),
            ByteArray(8) { if (it == 3) 0 else 'S'.code.toByte() },
            "S\u00E9SSSSSS".toByteArray(Charsets.UTF_8)
        )) {
            assertEquals(
                PasswordAdminValidationError.INVALID_SECRET,
                PasswordAdminEncoder.validate(manualRequest(bad))
            )
        }
    }

    @Test
    fun nameBoundariesOnNewAndTargetNames() {
        // ADD new_name: 1 and 15 accepted, empty/16/control/non-ASCII rejected.
        assertNull(PasswordAdminEncoder.validate(PasswordAdminRequest.addGenerate(local, "A", 1, 8)))
        assertNull(PasswordAdminEncoder.validate(PasswordAdminRequest.addGenerate(local, "A".repeat(15), 1, 8)))
        assertNull(PasswordAdminEncoder.validate(PasswordAdminRequest.addGenerate(local, "  A B  ", 1, 8)))
        for (bad in listOf("", "   ", "A".repeat(16), "A\u001FB", "A\u007FB", "caf\u00E9")) {
            val error = PasswordAdminEncoder.validate(PasswordAdminRequest.addGenerate(local, bad, 1, 8))
            assertTrue(
                "name='$bad' error=$error",
                error == PasswordAdminValidationError.INVALID_NEW_NAME ||
                    error == PasswordAdminValidationError.RESERVED_NAME
            )
        }
        for (reserved in listOf("meta", "Meta", " META ", " meta ")) {
            assertEquals(
                PasswordAdminValidationError.RESERVED_NAME,
                PasswordAdminEncoder.validate(PasswordAdminRequest.addGenerate(local, reserved, 1, 8))
            )
        }

        // UPDATE target_name and new_name boundaries.
        assertNull(
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.updateRename(local, "T", "N")
            )
        )
        assertNull(
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.updateRename(local, "T".repeat(15), "N".repeat(15))
            )
        )
        for (bad in listOf("", " ", "T".repeat(16), "T\u001F", "T\u007F", "\u00E9")) {
            val targetError = PasswordAdminEncoder.validate(
                PasswordAdminRequest.updateRename(local, bad, "New")
            )
            assertTrue(
                "target='$bad' error=$targetError",
                targetError == PasswordAdminValidationError.INVALID_TARGET_NAME ||
                    targetError == PasswordAdminValidationError.RESERVED_NAME
            )
            val newError = PasswordAdminEncoder.validate(
                PasswordAdminRequest.updateRename(local, "Old", bad)
            )
            assertTrue(
                "new='$bad' error=$newError",
                newError == PasswordAdminValidationError.INVALID_NEW_NAME ||
                    newError == PasswordAdminValidationError.RESERVED_NAME
            )
        }
        for (reserved in listOf("meta", "META", " Meta ")) {
            assertEquals(
                PasswordAdminValidationError.RESERVED_NAME,
                PasswordAdminEncoder.validate(PasswordAdminRequest.delete(local, reserved))
            )
            assertEquals(
                PasswordAdminValidationError.RESERVED_NAME,
                PasswordAdminEncoder.validate(PasswordAdminRequest.updateRename(local, reserved, "New"))
            )
            assertEquals(
                PasswordAdminValidationError.RESERVED_NAME,
                PasswordAdminEncoder.validate(PasswordAdminRequest.updateRename(local, "Old", reserved))
            )
        }
    }

    @Test
    fun flagsModesAndUnexpectedFieldsAreValidated() {
        val validLocal = local
        assertEquals(
            PasswordAdminValidationError.INVALID_FLAGS,
            PasswordAdminEncoder.validate(PasswordAdminRequest.setup(validLocal).copy(flags = 1))
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_FLAGS,
            PasswordAdminEncoder.validate(PasswordAdminRequest.addGenerate(validLocal, "Name", 1, 8).copy(flags = 2))
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_FLAGS,
            PasswordAdminEncoder.validate(PasswordAdminRequest.delete(validLocal, "Name").copy(flags = 1))
        )
        for (flags in listOf(0, 4, 5, -1, 255)) {
            assertEquals(
                "flags=$flags",
                PasswordAdminValidationError.INVALID_FLAGS,
                PasswordAdminEncoder.validate(
                    PasswordAdminRequest(
                        opcode = PasswordAdminOpcodes.UPDATE,
                        flags = flags,
                        localPassword = validLocal,
                        targetName = "Old",
                        newName = "New"
                    )
                )
            )
        }
        assertEquals(
            PasswordAdminValidationError.INVALID_MODE,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.addManual(validLocal, "Name", ascii("manualPass1")).copy(mode = 2)
            )
        )
        // UPDATE flags without replace password must carry zero mode/mask/gen_len/secret.
        assertEquals(
            PasswordAdminValidationError.INVALID_MODE,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.updateRename(validLocal, "Old", "New").copy(
                    mode = PasswordAdminLimits.MODE_MANUAL
                )
            )
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_CHARSET_MASK,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.updateRename(validLocal, "Old", "New").copy(charsetMask = 1)
            )
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_GENERATION_LENGTH,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.updateRename(validLocal, "Old", "New").copy(genLen = 16)
            )
        )
        assertEquals(
            PasswordAdminValidationError.UNEXPECTED_FIELD,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.updateRename(validLocal, "Old", "New").copy(secret = ascii("manualPass1"))
            )
        )
        // UPDATE without rename must have an empty new_name.
        assertEquals(
            PasswordAdminValidationError.UNEXPECTED_FIELD,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.updateReplaceGenerate(validLocal, "Old", 1, 8).copy(newName = "New")
            )
        )
        // SETUP/ADD must not carry target names; DELETE/SETUP must not carry new names/secrets.
        assertEquals(
            PasswordAdminValidationError.UNEXPECTED_FIELD,
            PasswordAdminEncoder.validate(PasswordAdminRequest.setup(validLocal).copy(targetName = "T"))
        )
        assertEquals(
            PasswordAdminValidationError.UNEXPECTED_FIELD,
            PasswordAdminEncoder.validate(PasswordAdminRequest.setup(validLocal).copy(newName = "N"))
        )
        assertEquals(
            PasswordAdminValidationError.UNEXPECTED_FIELD,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.addGenerate(validLocal, "Name", 1, 8).copy(targetName = "T")
            )
        )
        assertEquals(
            PasswordAdminValidationError.UNEXPECTED_FIELD,
            PasswordAdminEncoder.validate(PasswordAdminRequest.delete(validLocal, "Name").copy(newName = "N"))
        )
        assertEquals(
            PasswordAdminValidationError.UNEXPECTED_FIELD,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.delete(validLocal, "Name").copy(secret = ascii("manualPass1"))
            )
        )
        // SETUP/DELETE must keep mode/mask/gen_len zeroed.
        assertEquals(
            PasswordAdminValidationError.INVALID_MODE,
            PasswordAdminEncoder.validate(
                PasswordAdminRequest.setup(validLocal).copy(mode = PasswordAdminLimits.MODE_MANUAL)
            )
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_CHARSET_MASK,
            PasswordAdminEncoder.validate(PasswordAdminRequest.setup(validLocal).copy(charsetMask = 1))
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_GENERATION_LENGTH,
            PasswordAdminEncoder.validate(PasswordAdminRequest.setup(validLocal).copy(genLen = 8))
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_TARGET_NAME,
            PasswordAdminEncoder.validate(PasswordAdminRequest.delete(validLocal, ""))
        )
    }

    @Test
    fun unsupportedAndHypotheticalInputOpcodesHaveNoEncoderPath() {
        val supported = PasswordAdminOpcodes.ALL
        assertEquals(setOf(1, 2, 3, 4), supported)
        assertFalse(5 in supported)
        for (opcode in listOf(0, 5, 6, 7, 42, 255, -1)) {
            val request = PasswordAdminRequest(
                opcode = opcode,
                localPassword = local,
                targetName = "Name",
                newName = "Other"
            )
            assertEquals(
                "opcode=$opcode",
                PasswordAdminValidationError.UNSUPPORTED_OPCODE,
                PasswordAdminEncoder.validate(request)
            )
            val result = PasswordAdminEncoder.tryEncode(request)
            assertTrue(result is PasswordAdminEncodeResult.Invalid)
            assertEquals(
                PasswordAdminValidationError.UNSUPPORTED_OPCODE,
                (result as PasswordAdminEncodeResult.Invalid).error
            )
            try {
                PasswordAdminEncoder.encode(request)
                fail("Expected unsupported opcode $opcode to throw")
            } catch (e: PasswordAdminValidationException) {
                assertEquals(PasswordAdminValidationError.UNSUPPORTED_OPCODE, e.error)
            }
        }
    }

    @Test
    fun maximumFrameIs168BytesAndOverflowIsRejectedNotTruncated() {
        val maxLocal = ByteArray(64) { 'L'.code.toByte() }
        val maxSecret = ByteArray(64) { 'S'.code.toByte() }
        val maxRequest = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.UPDATE,
            flags = PasswordAdminFlags.RENAME or PasswordAdminFlags.REPLACE_PASSWORD,
            mode = PasswordAdminLimits.MODE_MANUAL,
            localPassword = maxLocal,
            targetName = "T".repeat(15),
            newName = "N".repeat(15),
            secret = maxSecret
        )
        assertNull(PasswordAdminEncoder.validate(maxRequest))
        val frame = PasswordAdminEncoder.encode(maxRequest)
        assertEquals(168, frame.size)
        assertEquals(64, frame[6].toInt() and 0xFF)
        assertEquals(15, frame[7].toInt() and 0xFF)
        assertEquals(15, frame[8].toInt() and 0xFF)
        assertEquals(64, frame[9].toInt() and 0xFF)

        // Any larger field pushes the frame past 168 bytes and must be rejected.
        val oversizedSecret = maxRequest.copy(secret = ByteArray(65) { 'S'.code.toByte() })
        assertTrue(PasswordAdminEncoder.validate(oversizedSecret) != null)
        try {
            PasswordAdminEncoder.encode(oversizedSecret)
            fail("Expected oversized command to be rejected")
        } catch (_: PasswordAdminValidationException) {
            // rejected, never truncated
        }
        val oversizedLocal = PasswordAdminRequest.setup(ByteArray(65) { 'L'.code.toByte() })
        assertTrue(PasswordAdminEncoder.validate(oversizedLocal) != null)
    }

    @Test
    fun tryEncodeMatchesEncodeAndReportsValidationErrors() {
        val valid = PasswordAdminRequest.addGenerate(local, "Wifi", 15, 16)
        val result = PasswordAdminEncoder.tryEncode(valid)
        assertTrue(result is PasswordAdminEncodeResult.Encoded)
        assertArrayEquals(
            PasswordAdminEncoder.encode(valid),
            (result as PasswordAdminEncodeResult.Encoded).frame
        )
        val invalid = PasswordAdminEncoder.tryEncode(PasswordAdminRequest.setup(ByteArray(7)))
        assertTrue(invalid is PasswordAdminEncodeResult.Invalid)
        assertEquals(
            PasswordAdminValidationError.INVALID_LOCAL_PASSWORD,
            (invalid as PasswordAdminEncodeResult.Invalid).error
        )
    }

    @Test
    fun mtuOneFrameCheck() {
        assertEquals(171, PasswordAdminMtu.requiredMtu(168))
        assertTrue(PasswordAdminMtu.canWrite(168, 171))
        assertFalse(PasswordAdminMtu.canWrite(168, 170))
        assertTrue(PasswordAdminMtu.canWrite(20, 23))
        assertFalse(PasswordAdminMtu.canWrite(21, 23))
        assertFalse(PasswordAdminMtu.canWrite(0, 512))
        assertFalse(PasswordAdminMtu.canWrite(169, 512))
        assertFalse(PasswordAdminMtu.canWrite(8, 22))
    }
}
