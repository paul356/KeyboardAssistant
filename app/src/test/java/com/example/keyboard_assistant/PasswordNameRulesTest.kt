// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordNameRulesTest {

    @Test
    fun trimsOnlyLeadingAndTrailingAsciiSpaces() {
        val result = PasswordNameRules.validate("  Alice Bob  ")
        assertTrue(result is PasswordNameValidation.Valid)
        result as PasswordNameValidation.Valid
        assertEquals("Alice Bob", result.display)
        assertEquals("alice bob", result.canonical)

        // Tabs are not trimmed and are not printable ASCII.
        val tab = PasswordNameRules.validate("\tAlice")
        assertEquals(
            PasswordNameValidation.Invalid(PasswordNameError.INVALID_CHARACTER),
            tab
        )
        // Internal spaces remain intact (including repeated spaces).
        val internal = PasswordNameRules.validate(" My  Key ")
        internal as PasswordNameValidation.Valid
        assertEquals("My  Key", internal.display)
        assertEquals("my  key", internal.canonical)
    }

    @Test
    fun emptyAndWhitespaceOnlyNamesAreRejected() {
        for (input in listOf("", " ", "   ", " ".repeat(15))) {
            assertEquals(
                "input='$input'",
                PasswordNameValidation.Invalid(PasswordNameError.EMPTY),
                PasswordNameRules.validate(input)
            )
        }
        assertNull(PasswordNameRules.canonicalKeyOrNull("   "))
    }

    @Test
    fun lengthBoundariesAreOneThroughFifteenAsciiBytes() {
        val one = PasswordNameRules.validate("a")
        assertTrue(one is PasswordNameValidation.Valid)
        val fifteen = PasswordNameRules.validate("A".repeat(15))
        assertTrue(fifteen is PasswordNameValidation.Valid)
        assertEquals("a".repeat(15), (fifteen as PasswordNameValidation.Valid).canonical)

        // Leading/trailing spaces do not count after trimming.
        val paddedFifteen = PasswordNameRules.validate("   " + "b".repeat(15) + "   ")
        assertTrue(paddedFifteen is PasswordNameValidation.Valid)
        assertEquals("b".repeat(15), (paddedFifteen as PasswordNameValidation.Valid).display)

        assertEquals(
            PasswordNameValidation.Invalid(PasswordNameError.TOO_LONG),
            PasswordNameRules.validate("A".repeat(16))
        )
        assertEquals(
            PasswordNameValidation.Invalid(PasswordNameError.TOO_LONG),
            PasswordNameRules.validate(" " + "A".repeat(16) + " ")
        )
    }

    @Test
    fun printableAsciiCharacterRangeIsEnforced() {
        // Space (0x20) allowed internally, tilde (0x7E) allowed.
        assertTrue(PasswordNameRules.validate("a b~") is PasswordNameValidation.Valid)
        // 0x1F, DEL (0x7F), NUL, non-ASCII rejected.
        for (input in listOf("a\u001Fb", "a\u007Fb", "a\u0000b", "caf\u00E9", "钥匙")) {
            val result = PasswordNameRules.validate(input)
            assertTrue(
                "input=$input result=$result",
                result is PasswordNameValidation.Invalid &&
                    (result.error == PasswordNameError.INVALID_CHARACTER ||
                        result.error == PasswordNameError.TOO_LONG)
            )
        }
        // Single non-ASCII character is over the byte range but short enough to hit character check.
        assertEquals(
            PasswordNameValidation.Invalid(PasswordNameError.INVALID_CHARACTER),
            PasswordNameRules.validate("\u00E9")
        )
    }

    @Test
    fun reservedMetaIsRejectedInEveryCaseAndSpaceVariant() {
        for (input in listOf(
            "meta", "Meta", "META", "mEtA",
            " meta", "meta ", "  MeTa  ", " meta "
        )) {
            assertEquals(
                "input='$input'",
                PasswordNameValidation.Invalid(PasswordNameError.RESERVED),
                PasswordNameRules.validate(input)
            )
        }
        // Similar but non-reserved names are allowed.
        for (input in listOf("metadata", "meta key", "meta1", "met")) {
            assertTrue("input='$input'", PasswordNameRules.validate(input) is PasswordNameValidation.Valid)
        }
    }

    @Test
    fun canonicalKeyFoldsAsciiCaseOnlyAndPreservesDisplay() {
        val original = PasswordNameRules.validate("Alice")
        original as PasswordNameValidation.Valid
        assertEquals("Alice", original.display)
        assertEquals("alice", original.canonical)
        assertEquals("alice", PasswordNameRules.canonicalKeyOrNull("  ALICE "))
        assertEquals("m\u00E9ta", PasswordNameRules.canonicalKeyOrNull("M\u00E9ta"))
        assertEquals("meta", PasswordNameRules.canonicalize("Meta"))
        assertEquals("meta", PasswordNameRules.canonicalize("META"))
    }

    @Test
    fun uniquenessComparesTrimmedCanonicalKeysAndExcludesOwnNameOnEdit() {
        val existing = listOf("Alice", "Bob")

        assertEquals(
            PasswordNameValidation.Invalid(PasswordNameError.DUPLICATE),
            PasswordNameRules.check(" ALICE ", existing)
        )
        assertEquals(
            PasswordNameValidation.Invalid(PasswordNameError.DUPLICATE),
            PasswordNameRules.check("bob", existing)
        )
        assertTrue(PasswordNameRules.check("Carol", existing) is PasswordNameValidation.Valid)

        // Edit: own name excluded from uniqueness (same case or case variant).
        assertTrue(
            PasswordNameRules.check("Alice", existing, ownName = "Alice") is PasswordNameValidation.Valid
        )
        assertTrue(
            PasswordNameRules.check("ALICE", existing, ownName = "Alice") is PasswordNameValidation.Valid
        )
        // Edit: collision with another record is still a duplicate.
        assertEquals(
            PasswordNameValidation.Invalid(PasswordNameError.DUPLICATE),
            PasswordNameRules.check("Bob", existing, ownName = "Alice")
        )
        // Own reserved/invalid names are still rejected.
        assertEquals(
            PasswordNameValidation.Invalid(PasswordNameError.RESERVED),
            PasswordNameRules.check(" Meta ", existing, ownName = "Alice")
        )
    }

    @Test
    fun ownNameExclusionRemovesOnlyOneDuplicateOccurrence() {
        val duplicateExisting = listOf("Alice", "alice")
        // Excluding one own occurrence leaves the other record's canonical collision.
        assertEquals(
            PasswordNameValidation.Invalid(PasswordNameError.DUPLICATE),
            PasswordNameRules.check("Alice", duplicateExisting, ownName = "Alice")
        )
    }

    @Test
    fun duplicateCanonicalKeysDetectCaseAndSpaceVariants() {
        assertEquals(
            setOf("alice", "bob"),
            PasswordNameRules.duplicateCanonicalKeys(
                listOf("Alice", " ALICE ", "Bob", "bob", "Carol", "   ")
            )
        )
        assertEquals(
            emptySet<String>(),
            PasswordNameRules.duplicateCanonicalKeys(listOf("Alice", "Bob", "meta", "meta key"))
        )
    }

    @Test
    fun recordAnalysisIsKeyedByNameAndFlagsUnmanageableLegacyRows() {
        val records = listOf(
            buildValidRecord(id = 1, name = " Alice "),
            buildValidRecord(id = 2, name = "alice"),
            buildValidRecord(id = 3, name = " Bob "),
            buildValidRecord(id = 4, name = "meta"),
            buildValidRecord(id = 5, name = "N".repeat(16)),
            buildValidRecord(id = 6, name = "GoodKey")
        )
        val infos = PasswordRecordNames.analyze(records)
        assertEquals(6, infos.size)

        assertEquals("Alice", infos[0].displayName)
        assertEquals("Alice", infos[0].displayTitle)
        assertTrue(infos[0].duplicateName)
        assertFalse(infos[0].manageable)
        assertNotNull(infos[0].unmanageableReason)

        assertEquals("alice", infos[1].displayName)
        assertTrue(infos[1].duplicateName)
        assertFalse(infos[1].manageable)

        assertEquals("Bob", infos[2].displayName)
        assertTrue(infos[2].manageable)
        assertTrue(infos[2].validation is PasswordNameValidation.Valid)

        assertEquals("meta", infos[3].displayName)
        assertFalse(infos[3].manageable)
        assertEquals(PasswordAdminValidationError.RESERVED_NAME.message, infos[3].unmanageableReason)

        assertFalse(infos[4].manageable)
        assertEquals(PasswordNameError.TOO_LONG.message, infos[4].unmanageableReason)

        assertEquals("GoodKey", infos[5].displayName)
        assertTrue(infos[5].manageable)
        // Internal record id remains only for raw backup export, never a display title.
        assertEquals(6, infos[5].record.id)
        assertFalse(infos[5].displayTitle.contains("ID"))

        assertEquals(
            listOf("Alice", "alice", "Bob", "meta", "N".repeat(16), "GoodKey"),
            PasswordRecordNames.existingNames(records)
        )
    }

    @Test
    fun addAndRenameChecksMapToAdminValidationErrors() {
        val records = listOf(
            buildValidRecord(id = 1, name = "Alice"),
            buildValidRecord(id = 2, name = "Bob")
        )
        assertEquals(
            PasswordAdminValidationError.DUPLICATE_NAME,
            PasswordManagementValidation.addNameError(" ALICE ", records)
        )
        assertEquals(
            PasswordAdminValidationError.RESERVED_NAME,
            PasswordManagementValidation.addNameError(" MeTa ", records)
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_NEW_NAME,
            PasswordManagementValidation.addNameError("   ", records)
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_NEW_NAME,
            PasswordManagementValidation.addNameError("N".repeat(16), records)
        )
        assertNull(PasswordManagementValidation.addNameError("Carol", records))

        // Own-name rename (same canonical key) allowed on the edited record.
        assertNull(PasswordManagementValidation.renameNameError("alice", "Alice", records))
        assertNull(PasswordManagementValidation.renameNameError(" Alice ", "Alice", records))
        // Collision with another record rejected.
        assertEquals(
            PasswordAdminValidationError.DUPLICATE_NAME,
            PasswordManagementValidation.renameNameError(" bob ", "Alice", records)
        )
        assertEquals(
            PasswordAdminValidationError.RESERVED_NAME,
            PasswordManagementValidation.renameNameError("meta", "Alice", records)
        )
        assertNull(PasswordManagementValidation.renameNameError("Carol", "Alice", records))
    }

    @Test
    fun targetChecksRejectReservedInvalidAndAmbiguousDuplicateNames() {
        val unique = listOf(buildValidRecord(id = 1, name = "Alice"))
        assertNull(PasswordManagementValidation.targetNameError("Alice", unique))
        // Missing target is allowed through to firmware NOT_FOUND.
        assertNull(PasswordManagementValidation.targetNameError("Missing", unique))
        assertEquals(
            PasswordAdminValidationError.RESERVED_NAME,
            PasswordManagementValidation.targetNameError("meta", unique)
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_TARGET_NAME,
            PasswordManagementValidation.targetNameError("", unique)
        )
        assertEquals(
            PasswordAdminValidationError.INVALID_TARGET_NAME,
            PasswordManagementValidation.targetNameError("N".repeat(16), unique)
        )

        val duplicates = listOf(
            buildValidRecord(id = 1, name = "Alice"),
            buildValidRecord(id = 2, name = "alice")
        )
        assertEquals(
            PasswordAdminValidationError.AMBIGUOUS_TARGET_NAME,
            PasswordManagementValidation.targetNameError("Alice", duplicates)
        )
    }
}
