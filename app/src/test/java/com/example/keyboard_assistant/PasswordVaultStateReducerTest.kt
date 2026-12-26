// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
            assertFalse(PasswordVaultStateReducer.canExport(state))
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
        val records = PasswordsUiState.Records(meta, listOf(buildValidRecord()), corruptCount = 1)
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
        val records = listOf(buildValidRecord(id = 1), buildValidRecord(id = 2, name = "Mail"))
        val mapped = PasswordVaultStateReducer.fromVaultResult(
            VaultReadResult.Records(meta, records, corruptIds = listOf(3, 4))
        )
        assertEquals(PasswordsUiState.Records(meta, records, corruptCount = 2), mapped)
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
    fun refreshAndExportGating() {
        val states = listOf(
            PasswordsUiState.Disconnected("Disconnected") to Pair(false, false),
            PasswordsUiState.Idle to Pair(true, false),
            PasswordsUiState.Loading to Pair(false, false),
            PasswordsUiState.Unsupported to Pair(false, false),
            PasswordsUiState.Uninitialized to Pair(true, false),
            PasswordsUiState.Empty(meta) to Pair(true, true),
            PasswordsUiState.Records(meta, listOf(buildValidRecord()), corruptCount = 0) to Pair(true, true),
            PasswordsUiState.Error("failed") to Pair(true, false)
        )
        for ((state, expected) in states) {
            assertEquals("refresh $state", expected.first, PasswordVaultStateReducer.canRefresh(state))
            assertEquals("export $state", expected.second, PasswordVaultStateReducer.canExport(state))
        }
        // Corrupt count alone does not block export when metadata is valid.
        assertTrue(
            PasswordVaultStateReducer.canExport(
                PasswordsUiState.Records(meta, emptyList(), corruptCount = 4)
            )
        )
    }
}
