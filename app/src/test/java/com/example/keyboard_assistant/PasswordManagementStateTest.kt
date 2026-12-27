// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordManagementStateTest {

    private val meta = buildValidMeta()

    private fun completed(
        opcode: Int,
        status: PasswordAdminStatus,
        lockout: Int = 0
    ): PasswordAdminOutcome = PasswordAdminOutcome.Completed(
        PasswordAdminResult(
            version = 1,
            opcode = opcode,
            status = status,
            lockoutRemainingSeconds = lockout
        )
    )

    @Test
    fun onlyOkAndSetupAlreadyInitializedRequireReload() {
        for (opcode in listOf(
            PasswordAdminOpcodes.SETUP,
            PasswordAdminOpcodes.ADD,
            PasswordAdminOpcodes.UPDATE,
            PasswordAdminOpcodes.DELETE
        )) {
            for (status in PasswordAdminStatus.entries) {
                val expected = status == PasswordAdminStatus.OK ||
                    (opcode == PasswordAdminOpcodes.SETUP &&
                        status == PasswordAdminStatus.ALREADY_INITIALIZED)
                assertEquals(
                    "opcode=$opcode status=$status",
                    expected,
                    PasswordManagementPolicy.requiresReload(opcode, status)
                )
            }
        }
    }

    @Test
    fun successOutcomesCloseDialogAndMapMessages() {
        for ((opcode, expectedMessage) in listOf(
            PasswordAdminOpcodes.SETUP to "Password vault initialized",
            PasswordAdminOpcodes.ADD to "Password added",
            PasswordAdminOpcodes.UPDATE to "Password updated",
            PasswordAdminOpcodes.DELETE to "Password deleted"
        )) {
            val busy = PasswordManagementReducer.onStart(PasswordManagementUiState(), opcode)
            assertTrue(busy.busy)
            assertEquals(opcode, busy.activeOpcode)
            val next = PasswordManagementReducer.onOutcome(
                busy,
                opcode,
                completed(opcode, PasswordAdminStatus.OK),
                reloadedOk = true
            )
            assertFalse(next.busy)
            assertNull(next.activeOpcode)
            assertFalse(next.requiresRefresh)
            val feedback = next.feedback
            assertNotNull(feedback)
            feedback!!
            assertFalse(feedback.isError)
            assertTrue(feedback.closeDialog)
            assertTrue(feedback.reloaded)
            assertEquals(PasswordAdminStatus.OK, feedback.status)
            assertEquals(expectedMessage, feedback.message)
        }
    }

    @Test
    fun successWithFailedReloadIsErrorAndRequiresRefresh() {
        val state = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.ADD,
            completed(PasswordAdminOpcodes.ADD, PasswordAdminStatus.OK),
            reloadedOk = false
        )
        val feedback = state.feedback!!
        assertTrue(feedback.isError)
        assertTrue(feedback.closeDialog)
        assertFalse(feedback.reloaded)
        assertTrue(feedback.message.contains("Refresh"))
        assertTrue(state.requiresRefresh)
    }

    @Test
    fun setupAlreadyInitializedReloadsAndClosesInsteadOfSuccess() {
        val state = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.SETUP,
            completed(PasswordAdminOpcodes.SETUP, PasswordAdminStatus.ALREADY_INITIALIZED),
            reloadedOk = true
        )
        val feedback = state.feedback!!
        assertFalse(feedback.isError)
        assertTrue(feedback.closeDialog)
        assertTrue(feedback.reloaded)
        assertEquals(PasswordAdminStatus.ALREADY_INITIALIZED, feedback.status)
        assertTrue(feedback.message.contains("already initialized"))
        assertFalse(state.requiresRefresh)

        val failedReload = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.SETUP,
            completed(PasswordAdminOpcodes.SETUP, PasswordAdminStatus.ALREADY_INITIALIZED),
            reloadedOk = false
        )
        assertTrue(failedReload.feedback!!.isError)
        assertTrue(failedReload.feedback!!.closeDialog)
        assertTrue(failedReload.requiresRefresh)
    }

    @Test
    fun everyErrorStatusLeavesListUnchangedAndKeepsDialogOpen() {
        val currentList = listOf(buildValidRecord(name = "Alice"))
        val currentState = PasswordsUiState.Records(meta, currentList, corruptNames = emptyList())
        val reloadedState = PasswordsUiState.Records(
            meta,
            listOf(buildValidRecord(name = "Alice"), buildValidRecord(name = "Bob")),
            corruptNames = emptyList()
        )
        for (opcode in listOf(
            PasswordAdminOpcodes.ADD,
            PasswordAdminOpcodes.UPDATE,
            PasswordAdminOpcodes.DELETE
        )) {
            for (status in PasswordAdminStatus.entries) {
                if (status == PasswordAdminStatus.OK) continue
                val outcome = completed(opcode, status, lockout = if (status == PasswordAdminStatus.LOCKED) 60 else 0)
                val state = PasswordManagementReducer.onOutcome(
                    PasswordManagementUiState(),
                    opcode,
                    outcome,
                    reloadedOk = true
                )
                val feedback = state.feedback!!
                assertTrue("opcode=$opcode status=$status", feedback.isError)
                assertFalse("opcode=$opcode status=$status", feedback.closeDialog)
                assertFalse(feedback.reloaded)
                assertFalse(state.requiresRefresh)
                assertEquals(
                    PasswordAdminMessages.describe(
                        status,
                        if (status == PasswordAdminStatus.LOCKED) 60 else 0
                    ),
                    feedback.message
                )
                // Pure vault flow only replaces the snapshot when reload is required.
                assertEquals(
                    "opcode=$opcode status=$status",
                    currentState,
                    PasswordManagementFlow.nextVaultState(currentState, opcode, outcome, reloadedState)
                )
            }
            // SETUP errors other than ALREADY_INITIALIZED also do not reload.
            for (status in PasswordAdminStatus.entries) {
                if (status == PasswordAdminStatus.OK ||
                    status == PasswordAdminStatus.ALREADY_INITIALIZED
                ) continue
                val outcome = completed(PasswordAdminOpcodes.SETUP, status)
                assertEquals(
                    currentState,
                    PasswordManagementFlow.nextVaultState(
                        currentState,
                        PasswordAdminOpcodes.SETUP,
                        outcome,
                        reloadedState
                    )
                )
            }
        }
    }

    @Test
    fun reloadableOutcomesReplaceSnapshot() {
        val currentState = PasswordsUiState.Records(meta, emptyList(), corruptNames = emptyList())
        val reloadedState = PasswordsUiState.Records(
            meta,
            listOf(buildValidRecord(name = "Bob")),
            corruptNames = emptyList()
        )
        for (opcode in listOf(
            PasswordAdminOpcodes.SETUP,
            PasswordAdminOpcodes.ADD,
            PasswordAdminOpcodes.UPDATE,
            PasswordAdminOpcodes.DELETE
        )) {
            val ok = completed(opcode, PasswordAdminStatus.OK)
            assertEquals(
                reloadedState,
                PasswordManagementFlow.nextVaultState(currentState, opcode, ok, reloadedState)
            )
        }
        val setupAlready = completed(PasswordAdminOpcodes.SETUP, PasswordAdminStatus.ALREADY_INITIALIZED)
        assertEquals(
            reloadedState,
            PasswordManagementFlow.nextVaultState(
                currentState,
                PasswordAdminOpcodes.SETUP,
                setupAlready,
                reloadedState
            )
        )
    }

    @Test
    fun firmwareMessagesIncludeDuplicateReservedBadAuthLockedSeconds() {
        val duplicate = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.ADD,
            completed(PasswordAdminOpcodes.ADD, PasswordAdminStatus.DUPLICATE_NAME)
        ).feedback!!
        assertEquals("Name already exists", duplicate.message)
        assertEquals(PasswordAdminStatus.DUPLICATE_NAME, duplicate.status)

        val reserved = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.UPDATE,
            completed(PasswordAdminOpcodes.UPDATE, PasswordAdminStatus.RESERVED_NAME)
        ).feedback!!
        assertTrue(reserved.message.contains("meta"))
        assertEquals(PasswordAdminStatus.RESERVED_NAME, reserved.status)

        val badAuth = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.DELETE,
            completed(PasswordAdminOpcodes.DELETE, PasswordAdminStatus.BAD_AUTH)
        ).feedback!!
        assertEquals("Incorrect local password", badAuth.message)

        val badAuthWithRemaining = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.DELETE,
            completed(PasswordAdminOpcodes.DELETE, PasswordAdminStatus.BAD_AUTH, lockout = 60)
        ).feedback!!
        assertTrue(badAuthWithRemaining.message.contains("Incorrect local password"))
        assertTrue(badAuthWithRemaining.message.contains("60"))
        assertEquals(60, badAuthWithRemaining.lockoutRemainingSeconds)

        val locked = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.ADD,
            completed(PasswordAdminOpcodes.ADD, PasswordAdminStatus.LOCKED, lockout = 60)
        ).feedback!!
        assertTrue(locked.message.contains("60"))
        assertEquals(60, locked.lockoutRemainingSeconds)
    }

    @Test
    fun nonFirmwareOutcomesMapToFeedbackAndRefreshRequirement() {
        val invalid = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.ADD,
            PasswordAdminOutcome.Invalid(PasswordAdminValidationError.DUPLICATE_NAME)
        )
        assertTrue(invalid.feedback!!.isError)
        assertFalse(invalid.feedback!!.closeDialog)
        assertEquals("Name already exists", invalid.feedback!!.message)
        assertFalse(invalid.requiresRefresh)

        val unsupported = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.ADD,
            PasswordAdminOutcome.Unsupported("no admin chars")
        )
        assertEquals("no admin chars", unsupported.feedback!!.message)
        assertFalse(unsupported.requiresRefresh)

        val unknown = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.SETUP,
            PasswordAdminOutcome.TransportError("outcome unknown; Refresh", requiresRefresh = true)
        )
        assertTrue(unknown.requiresRefresh)
        assertTrue(unknown.feedback!!.isError)

        val cancelled = PasswordManagementReducer.onOutcome(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.SETUP,
            PasswordAdminOutcome.Cancelled("cancelled")
        )
        assertTrue(cancelled.feedback!!.isError)
        assertTrue(cancelled.requiresRefresh)
        assertEquals("cancelled", cancelled.feedback!!.message)
    }

    @Test
    fun busyDisconnectAndRefreshReducers() {
        val busy = PasswordManagementReducer.onStart(PasswordManagementUiState(), PasswordAdminOpcodes.ADD)
        assertTrue(busy.busy)
        val disconnected = PasswordManagementReducer.onDisconnected(busy)
        assertFalse(disconnected.busy)
        assertNull(disconnected.activeOpcode)
        assertTrue(disconnected.requiresRefresh)
        assertNull(disconnected.feedback)

        val requiresRefresh = PasswordManagementUiState(requiresRefresh = true)
        assertFalse(PasswordManagementReducer.onRefreshCompleted(requiresRefresh).requiresRefresh)
        val feedback = PasswordManagementFeedback(PasswordAdminOpcodes.ADD, "x", isError = false)
        val cleared = PasswordManagementReducer.clearFeedback(
            PasswordManagementUiState(feedback = feedback)
        )
        assertNull(cleared.feedback)

        val localRejection = PasswordManagementReducer.onLocalRejection(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.SETUP,
            "not ready",
            PasswordAdminStatus.BUSY
        )
        assertTrue(localRejection.feedback!!.isError)
        assertEquals(PasswordAdminStatus.BUSY, localRejection.feedback!!.status)

        val validationError = PasswordManagementReducer.onValidationError(
            PasswordManagementUiState(),
            PasswordAdminOpcodes.ADD,
            PasswordAdminValidationError.RESERVED_NAME
        )
        assertEquals("Name 'meta' is reserved", validationError.feedback!!.message)
        assertFalse(validationError.busy)
    }

    @Test
    fun requiresRefreshRejectsAllAdminEntriesUntilSuccessfulRefresh() {
        for (opcode in listOf(
            PasswordAdminOpcodes.SETUP,
            PasswordAdminOpcodes.ADD,
            PasswordAdminOpcodes.UPDATE,
            PasswordAdminOpcodes.DELETE
        )) {
            val requiresRefresh = PasswordManagementUiState(requiresRefresh = true)
            var supportProbes = 0
            val decision = PasswordAdminEntryGuard.evaluate(
                current = requiresRefresh,
                opcode = opcode,
                connected = true,
                adminSupported = { supportProbes++; true }
            )
            assertTrue("opcode=$opcode decision=$decision", decision is PasswordAdminEntryDecision.Rejected)
            val rejected = (decision as PasswordAdminEntryDecision.Rejected).state
            assertEquals("opcode=$opcode", 0, supportProbes)
            assertTrue(rejected.requiresRefresh)
            assertFalse(rejected.busy)
            assertNull(rejected.activeOpcode)
            assertTrue(rejected.feedback!!.isError)
            assertFalse(rejected.feedback!!.closeDialog)
            assertEquals(
                PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE,
                rejected.feedback!!.message
            )
            // The launch path applies the same guard before generation/emit.
            assertEquals(
                rejected,
                PasswordAdminEntryGuard.rejectForState(requiresRefresh, opcode)
            )
            // Reducer invariant: onStart cannot enter busy while refresh is required.
            assertEquals(
                rejected,
                PasswordManagementReducer.onStart(requiresRefresh, opcode)
            )

            // Only a completed refresh clears the requirement; then starts are allowed.
            val refreshed = PasswordManagementReducer.onRefreshCompleted(rejected)
            assertFalse(refreshed.requiresRefresh)
            val allowed = PasswordAdminEntryGuard.evaluate(
                current = refreshed,
                opcode = opcode,
                connected = true,
                adminSupported = { supportProbes++; true }
            )
            assertTrue(allowed is PasswordAdminEntryDecision.Allowed)
            assertEquals(1, supportProbes)
            assertNull(PasswordAdminEntryGuard.rejectForState(refreshed, opcode))
            val started = PasswordManagementReducer.onStart(refreshed, opcode)
            assertTrue(started.busy)
            assertEquals(opcode, started.activeOpcode)
            assertFalse(started.requiresRefresh)
        }
    }

    @Test
    fun unknownOrCancelledOutcomeRequiresRefreshBeforeAnyOperation() {
        val outcomes = listOf(
            PasswordAdminOutcome.TransportError("outcome unknown", requiresRefresh = true),
            PasswordAdminOutcome.Cancelled("cancelled")
        )
        for (outcome in outcomes) {
            val blocked = PasswordManagementReducer.onOutcome(
                PasswordManagementUiState(),
                PasswordAdminOpcodes.ADD,
                outcome
            )
            assertTrue(blocked.requiresRefresh)
            for (opcode in listOf(
                PasswordAdminOpcodes.SETUP,
                PasswordAdminOpcodes.ADD,
                PasswordAdminOpcodes.UPDATE,
                PasswordAdminOpcodes.DELETE
            )) {
                var supportProbes = 0
                val decision = PasswordAdminEntryGuard.evaluate(
                    current = blocked,
                    opcode = opcode,
                    connected = true,
                    adminSupported = { supportProbes++; true }
                )
                assertTrue(decision is PasswordAdminEntryDecision.Rejected)
                assertEquals(0, supportProbes)
                val rejected = (decision as PasswordAdminEntryDecision.Rejected).state
                assertTrue(rejected.requiresRefresh)
                assertFalse(rejected.busy)
                assertEquals(PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE, rejected.feedback!!.message)
            }
            // A failed/incomplete refresh (no onRefreshCompleted) leaves the guard active.
            val stillBlocked = PasswordManagementReducer.onLocalRejection(
                blocked,
                PasswordAdminOpcodes.DELETE,
                PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE
            )
            assertTrue(stillBlocked.requiresRefresh)
        }
    }

    @Test
    fun entryGuardRejectsBusyDisconnectedAndUnsupportedStates() {
        var supportProbes = 0
        val busyDecision = PasswordAdminEntryGuard.evaluate(
            current = PasswordManagementUiState(busy = true),
            opcode = PasswordAdminOpcodes.ADD,
            connected = true,
            adminSupported = { supportProbes++; true }
        )
        val busyRejected = (busyDecision as PasswordAdminEntryDecision.Rejected).state
        assertEquals(0, supportProbes)
        assertEquals(PasswordAdminStatus.BUSY, busyRejected.feedback!!.status)
        assertFalse(busyRejected.requiresRefresh)

        val disconnectedDecision = PasswordAdminEntryGuard.evaluate(
            current = PasswordManagementUiState(),
            opcode = PasswordAdminOpcodes.SETUP,
            connected = false,
            adminSupported = { supportProbes++; true }
        )
        val disconnected = (disconnectedDecision as PasswordAdminEntryDecision.Rejected).state
        assertEquals(0, supportProbes)
        assertEquals("Keyboard is not connected", disconnected.feedback!!.message)

        val unsupportedDecision = PasswordAdminEntryGuard.evaluate(
            current = PasswordManagementUiState(),
            opcode = PasswordAdminOpcodes.UPDATE,
            connected = true,
            adminSupported = { supportProbes++; false }
        )
        val unsupported = (unsupportedDecision as PasswordAdminEntryDecision.Rejected).state
        assertEquals(1, supportProbes)
        assertTrue(unsupported.feedback!!.message.contains("does not support"))

        val allowed = PasswordAdminEntryGuard.evaluate(
            current = PasswordManagementUiState(),
            opcode = PasswordAdminOpcodes.DELETE,
            connected = true,
            adminSupported = { supportProbes++; true }
        )
        assertTrue(allowed is PasswordAdminEntryDecision.Allowed)
        assertEquals(2, supportProbes)
        assertNull(PasswordAdminEntryGuard.rejectForState(PasswordManagementUiState(), PasswordAdminOpcodes.DELETE))
    }

    @Test
    fun gatingDisablesManagementWhenUnsupportedBusyOrRefreshRequired() {
        val records = PasswordsUiState.Records(meta, emptyList(), corruptNames = emptyList())
        val empty = PasswordsUiState.Empty(meta)
        val uninitialized = PasswordsUiState.Uninitialized
        val idle = PasswordManagementUiState()

        assertTrue(PasswordManagementGating.canManage(records, idle, adminSupported = true))
        assertTrue(PasswordManagementGating.canManage(empty, idle, adminSupported = true))
        assertFalse(PasswordManagementGating.canManage(records, idle, adminSupported = false))
        assertFalse(PasswordManagementGating.canManage(uninitialized, idle, adminSupported = true))
        assertFalse(
            PasswordManagementGating.canManage(
                records,
                PasswordManagementUiState(busy = true),
                adminSupported = true
            )
        )
        assertFalse(
            PasswordManagementGating.canManage(
                records,
                PasswordManagementUiState(requiresRefresh = true),
                adminSupported = true
            )
        )

        assertTrue(PasswordManagementGating.canSetup(uninitialized, idle, adminSupported = true))
        assertFalse(PasswordManagementGating.canSetup(records, idle, adminSupported = true))
        assertFalse(PasswordManagementGating.canSetup(uninitialized, idle, adminSupported = false))

        assertTrue(PasswordManagementGating.canRefresh(records, idle))
        assertFalse(PasswordManagementGating.canRefresh(records, PasswordManagementUiState(busy = true)))
        assertFalse(PasswordManagementGating.canRefresh(PasswordsUiState.Disconnected("x"), idle))

        assertTrue(PasswordManagementGating.canExport(records, idle, isExporting = false))
        assertFalse(PasswordManagementGating.canExport(records, idle, isExporting = true))
        assertFalse(
            PasswordManagementGating.canExport(
                records,
                PasswordManagementUiState(requiresRefresh = true),
                isExporting = false
            )
        )
        assertFalse(
            PasswordManagementGating.canExport(
                PasswordsUiState.Uninitialized,
                idle,
                isExporting = false
            )
        )
    }

    @Test
    fun characterSetSelectionCannotClearLastCheckedOption() {
        assertEquals(14, PasswordCharsetSelection.toggle(15, 1, false).mask)
        assertEquals(15, PasswordCharsetSelection.toggle(14, 1, true).mask)
        // Clearing the final checked set is rejected and keeps it checked.
        val rejected = PasswordCharsetSelection.toggle(PasswordCharsetBits.SYMBOLS, PasswordCharsetBits.SYMBOLS, false)
        assertTrue(rejected.rejectedLast)
        assertEquals(PasswordCharsetBits.SYMBOLS, rejected.mask)
        // Other masks keep at least one bit.
        for (bit in listOf(1, 2, 4, 8)) {
            val only = PasswordCharsetSelection.toggle(0, bit, true)
            assertFalse(only.rejectedLast)
            assertEquals(bit, only.mask)
            val attempt = PasswordCharsetSelection.toggle(only.mask, bit, false)
            assertTrue(attempt.rejectedLast)
            assertEquals(bit, attempt.mask)
        }
        assertTrue(PasswordCharsetSelection.LAST_SET_MESSAGE.contains("At least one"))
    }

    @Test
    fun secretAndGenerationLengthValidationBoundaries() {
        for (valid in listOf("a".repeat(8), "A".repeat(64), "!@#$%^&*()_+-=[]{}")) {
            assertNull("value=$valid", PasswordSecretRules.validate(valid))
        }
        for (invalid in listOf(
            "",
            "a".repeat(7),
            "a".repeat(65),
            "has space",
            "tab\there",
            "ctrl\u001Fchars",
            "del\u007Fchars",
            "non\u00E9ascii",
            "nul\u0000char"
        )) {
            assertNotNull("value=$invalid", PasswordSecretRules.validate(invalid))
        }
        val validBytes = PasswordSecretRules.toAsciiBytes("L".repeat(8))
        assertNotNull(validBytes)
        assertNull(PasswordSecretRules.validateBytes(validBytes!!))
        assertNull(PasswordSecretRules.toAsciiBytes("has space"))

        for (valid in listOf(8, 16, 64)) {
            assertTrue(PasswordGenerationRules.isValidLength(valid))
        }
        for (invalid in listOf(-1, 0, 7, 65, 255)) {
            assertFalse(PasswordGenerationRules.isValidLength(invalid))
        }
        assertEquals(16, PasswordGenerationRules.DEFAULT_LENGTH)
        assertEquals(8, PasswordGenerationRules.MIN_LENGTH)
        assertEquals(64, PasswordGenerationRules.MAX_LENGTH)
    }

    @Test
    fun recordNameInfoSupportsNameKeyedActionsWithoutStorageId() {
        val records = listOf(
            buildValidRecord(name = "Email"),
            buildValidRecord(name = "Bank Card")
        )
        val infos = PasswordRecordNames.analyze(records)
        assertEquals(listOf("Email", "Bank Card"), infos.map { it.displayName })
        assertTrue(infos.all { it.manageable })
        // Targeting uses plaintext trimmed names, not IDs.
        assertNull(PasswordManagementValidation.targetNameError("Email", records))
        assertEquals(
            PasswordAdminValidationError.RESERVED_NAME,
            PasswordManagementValidation.targetNameError("meta", records)
        )
    }
}
