// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

enum class PasswordConnectionPhase {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED,
    ERROR
}

/**
 * UI state for the read-only Passwords tab.
 * Disconnected covers not-connected, scanning, connecting and connection error.
 */
sealed interface PasswordsUiState {
    data class Disconnected(val statusText: String) : PasswordsUiState
    object Idle : PasswordsUiState
    object Loading : PasswordsUiState
    object Unsupported : PasswordsUiState
    object Uninitialized : PasswordsUiState
    data class Empty(val meta: VaultMeta) : PasswordsUiState
    data class Records(
        val meta: VaultMeta,
        val records: List<VaultRecord>,
        val corruptNames: List<String>
    ) : PasswordsUiState
    data class Error(val message: String) : PasswordsUiState
}

object PasswordVaultStateReducer {
    fun onConnectionState(
        current: PasswordsUiState,
        phase: PasswordConnectionPhase,
        statusText: String
    ): PasswordsUiState {
        return when (phase) {
            PasswordConnectionPhase.CONNECTED -> when (current) {
                is PasswordsUiState.Empty,
                is PasswordsUiState.Records,
                is PasswordsUiState.Unsupported -> current
                else -> PasswordsUiState.Idle
            }
            else -> PasswordsUiState.Disconnected(statusText)
        }
    }

    fun fromVaultResult(result: VaultReadResult): PasswordsUiState {
        return when (result) {
            is VaultReadResult.Unsupported -> PasswordsUiState.Unsupported
            is VaultReadResult.Uninitialized -> PasswordsUiState.Uninitialized
            is VaultReadResult.Empty -> PasswordsUiState.Empty(result.meta)
            is VaultReadResult.Records -> PasswordsUiState.Records(
                meta = result.meta,
                records = result.records,
                corruptNames = result.corruptNames
            )
            is VaultReadResult.Error -> PasswordsUiState.Error(result.message)
            is VaultReadResult.Cancelled -> PasswordsUiState.Error(result.message)
        }
    }

    fun fromCacheEntry(entry: VaultCacheEntry): PasswordsUiState {
        return if (entry.records.isEmpty()) {
            PasswordsUiState.Empty(entry.meta)
        } else {
            PasswordsUiState.Records(
                meta = entry.meta,
                records = entry.records,
                corruptNames = emptyList()
            )
        }
    }

    fun canRefresh(state: PasswordsUiState): Boolean {
        return when (state) {
            is PasswordsUiState.Disconnected,
            PasswordsUiState.Loading,
            PasswordsUiState.Unsupported -> false
            PasswordsUiState.Idle,
            PasswordsUiState.Uninitialized,
            is PasswordsUiState.Empty,
            is PasswordsUiState.Records,
            is PasswordsUiState.Error -> true
        }
    }

}
