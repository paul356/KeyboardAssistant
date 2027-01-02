// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Clock

object PasswordVaultLocalBackupPolicy {
    fun isEligible(state: PasswordsUiState): Boolean {
        return state is PasswordsUiState.Empty || state is PasswordsUiState.Records
    }

    fun isEligibleAfterRefresh(result: VaultReadResult): Boolean {
        return result is VaultReadResult.Empty || result is VaultReadResult.Records
    }
}

/** Log-safe failure description: error class only, never payload/messages. */
object LocalBackupFailureLog {
    fun message(result: LocalBackupResult.Failed): String {
        return "Local password backup failed: ${result.errorClassName}"
    }

    fun exportMessage(errorClassName: String): String {
        return "Password backup export failed: $errorClassName"
    }
}

/**
 * Legacy single-snapshot coordinator retained for revision-unsupported
 * firmware (the PR #10 `vault-backup/latest.json` v2 snapshot). Revision-capable
 * firmware uses the per-address v3 cache coordinator instead, and user-initiated
 * export always uses the v3 cache builder.
 * Saves are serialized and tagged so a stale state can never overwrite a newer
 * snapshot; failures leave the previous file untouched and report only the
 * error class.
 */
class PasswordVaultLocalBackupCoordinator(
    private val store: LocalBackupStore,
    private val base64: Base64TextEncoder,
    private val clock: Clock = Clock.systemDefaultZone()
) {
    private val writeMutex = Mutex()

    @Volatile
    private var latestToken = 0L

    fun currentTimestamp(): String = PasswordBackupExport.exportTimestamp(clock)

    fun currentToken(): Long = synchronized(this) { latestToken }

    fun nextToken(): Long = synchronized(this) { ++latestToken }

    fun isLatestToken(token: Long): Boolean = synchronized(this) { token == latestToken }

    /** Eligibility + state conversion + shared legacy v2 payload build for a refresh result. */
    fun prepareRefreshBackup(
        result: VaultReadResult,
        deviceName: String,
        savedAt: String = currentTimestamp()
    ): LocalVaultBackup? {
        if (!PasswordVaultLocalBackupPolicy.isEligibleAfterRefresh(result)) {
            return null
        }
        val state = PasswordVaultStateReducer.fromVaultResult(result)
        return buildLocalBackup(state, deviceName, savedAt)
    }

    /** Eligibility + next vault state + shared legacy v2 payload build for an admin reload. */
    fun prepareAdminReloadBackup(
        current: PasswordsUiState,
        opcode: Int,
        outcome: PasswordAdminOutcome,
        reloadedState: PasswordsUiState,
        reloadedOk: Boolean,
        deviceName: String,
        savedAt: String = currentTimestamp()
    ): LocalVaultBackup? {
        val requiresReload = outcome is PasswordAdminOutcome.Completed &&
            PasswordManagementPolicy.requiresReload(opcode, outcome.result.status)
        if (!requiresReload || !reloadedOk) {
            return null
        }
        val nextState = PasswordManagementFlow.nextVaultState(
            current = current,
            opcode = opcode,
            outcome = outcome,
            reloadedState = reloadedState
        )
        if (!PasswordVaultLocalBackupPolicy.isEligible(nextState)) {
            return null
        }
        return buildLocalBackup(nextState, deviceName, savedAt)
    }

    /**
     * Loads the persisted status on [dispatcher] only when no save has been
     * requested since [token]. Returns null for a stale load.
     */
    suspend fun loadStatusForToken(
        token: Long,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): LocalBackupStatus? {
        return withContext(dispatcher) {
            if (!isLatestToken(token)) {
                return@withContext null
            }
            val status = loadStatus()
            if (isLatestToken(token)) status else null
        }
    }

    /**
     * Saves [backup] on [dispatcher] under a mutex. Only the most recently
     * requested token may write, so overlapping refreshes finish with the
     * newest state and older pending saves become [LocalBackupResult.Skipped].
     */
    suspend fun saveSerialized(
        token: Long,
        backup: LocalVaultBackup,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): LocalBackupResult {
        return withContext(dispatcher) {
            writeMutex.withLock {
                if (token != latestToken) {
                    LocalBackupResult.Skipped
                } else {
                    writeBackup(backup)
                }
            }
        }
    }

    private fun buildLocalBackup(
        state: PasswordsUiState,
        deviceName: String,
        savedAt: String
    ): LocalVaultBackup? {
        val payload = PasswordBackupExport.buildLegacyV2Payload(
            state = state,
            deviceName = deviceName,
            exportedAt = savedAt,
            base64 = base64
        ) ?: return null
        val recordCount = when (state) {
            is PasswordsUiState.Empty -> 0
            is PasswordsUiState.Records -> state.records.size
            else -> return null
        }
        return LocalVaultBackup(
            localSnapshotSchema = LocalVaultBackup.SCHEMA_VERSION,
            savedAt = savedAt,
            recordCount = recordCount,
            deviceName = deviceName,
            payloadSchemaVersion = PasswordBackupJson.LEGACY_VERSION,
            payload = payload
        )
    }

    private fun loadStatus(): LocalBackupStatus {
        return when (val read = safeRead()) {
            LocalBackupReadResult.Missing -> LocalBackupStatus.None
            is LocalBackupReadResult.Loaded -> read.backup.toSavedStatus()
            is LocalBackupReadResult.Corrupt -> LocalBackupStatus.Failed(
                message = "Local backup unavailable",
                lastSaved = null
            )
        }
    }

    private fun writeBackup(backup: LocalVaultBackup): LocalBackupResult {
        return try {
            store.write(backup)
            LocalBackupResult.Saved(backup)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val previous = (safeRead() as? LocalBackupReadResult.Loaded)?.backup
            LocalBackupResult.Failed(
                errorClassName = e.javaClass.simpleName,
                previous = previous
            )
        }
    }

    private fun safeRead(): LocalBackupReadResult {
        return try {
            store.read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LocalBackupReadResult.Corrupt("Snapshot could not be read")
        }
    }
}
