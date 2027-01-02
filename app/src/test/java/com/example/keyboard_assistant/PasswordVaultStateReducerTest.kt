// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PasswordVaultStateReducerTest {

    private val meta = buildValidMeta()

    @Test
    fun nonConnectedPhasesGateToDisconnectedStatus() {
        val initial = PasswordsUiState.Idle
        for (phase in listOf(
            PasswordConnectionPhase.DISCONNECTED,
            PasswordConnectionPhase.SCANNING,
            PasswordConnectionPhase.CONNECTING,
            PasswordConnectionPhase.ERROR
        )) {
            val state = PasswordVaultStateReducer.onConnectionState(initial, phase, "status-$phase")
            assertEquals(PasswordsUiState.Disconnected("status-$phase"), state)
            assertFalse(PasswordVaultStateReducer.canRefresh(state))
        }
    }

    @Test
    fun connectedPhaseStartsIdleOrKeepsLoadedSnapshot() {
        assertEquals(
            PasswordsUiState.Idle,
            PasswordVaultStateReducer.onConnectionState(
                PasswordsUiState.Disconnected("Disconnected"),
                PasswordConnectionPhase.CONNECTED,
                "Connected"
            )
        )
        val records = PasswordsUiState.Records(meta, listOf(buildValidRecord()), corruptNames = listOf("Bad"))
        assertEquals(
            records,
            PasswordVaultStateReducer.onConnectionState(records, PasswordConnectionPhase.CONNECTED, "Connected")
        )
        val empty = PasswordsUiState.Empty(meta)
        assertEquals(
            empty,
            PasswordVaultStateReducer.onConnectionState(empty, PasswordConnectionPhase.CONNECTED, "Connected")
        )
        // Loading does not survive a fresh Connected notification.
        assertEquals(
            PasswordsUiState.Idle,
            PasswordVaultStateReducer.onConnectionState(
                PasswordsUiState.Loading,
                PasswordConnectionPhase.CONNECTED,
                "Connected"
            )
        )
    }

    @Test
    fun vaultResultsMapToUiStates() {
        assertEquals(
            PasswordsUiState.Unsupported,
            PasswordVaultStateReducer.fromVaultResult(VaultReadResult.Unsupported("nope"))
        )
        assertEquals(
            PasswordsUiState.Uninitialized,
            PasswordVaultStateReducer.fromVaultResult(VaultReadResult.Uninitialized)
        )
        assertEquals(
            PasswordsUiState.Empty(meta),
            PasswordVaultStateReducer.fromVaultResult(VaultReadResult.Empty(meta))
        )
        val records = listOf(buildValidRecord(), buildValidRecord(name = "Mail"))
        val mapped = PasswordVaultStateReducer.fromVaultResult(
            VaultReadResult.Records(meta, records, corruptNames = listOf("Bad One", "Bad Two"))
        )
        assertEquals(
            PasswordsUiState.Records(meta, records, corruptNames = listOf("Bad One", "Bad Two")),
            mapped
        )
        assertEquals(
            PasswordsUiState.Error("meta corrupt"),
            PasswordVaultStateReducer.fromVaultResult(VaultReadResult.Error("meta corrupt"))
        )
        assertEquals(
            PasswordsUiState.Error("cancelled"),
            PasswordVaultStateReducer.fromVaultResult(VaultReadResult.Cancelled("cancelled"))
        )
    }

    @Test
    fun refreshGating() {
        val states = listOf(
            PasswordsUiState.Disconnected("Disconnected") to false,
            PasswordsUiState.Idle to true,
            PasswordsUiState.Loading to false,
            PasswordsUiState.Unsupported to false,
            PasswordsUiState.Uninitialized to true,
            PasswordsUiState.Empty(meta) to true,
            PasswordsUiState.Records(meta, listOf(buildValidRecord()), corruptNames = emptyList()) to true,
            PasswordsUiState.Error("failed") to true
        )
        for ((state, expected) in states) {
            assertEquals("refresh $state", expected, PasswordVaultStateReducer.canRefresh(state))
        }
    }

    @Test
    fun recordAndStateModelsUseNamesOnlyWithoutNumericIdFields() {
        fun instanceFields(type: Class<*>): Set<String> = type.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()

        val recordFields = instanceFields(VaultRecord::class.java)
        assertFalse("id" in recordFields)
        assertEquals(
            setOf("name", "nonce", "ciphertext", "tag", "rawRecord"),
            recordFields
        )
        val infoFields = instanceFields(PasswordRecordInfo::class.java)
        assertFalse("id" in infoFields)
        val stateFields = instanceFields(PasswordsUiState.Records::class.java)
        assertFalse("id" in stateFields)
        assertFalse("corruptIds" in stateFields)
        assertEquals(setOf("meta", "records", "corruptNames"), stateFields)
    }
}
