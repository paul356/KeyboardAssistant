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

/** Explicit SAF export path; never invoked by automatic local snapshot saves. */
fun interface ExplicitBackupExportPort {
    fun export(payload: String, fileName: String)
}

object PasswordVaultLocalBackupPolicy {
    fun isEligible(state: PasswordsUiState): Boolean {
        return state is PasswordsUiState.Empty || state is PasswordsUiState.Records
    }

    fun isEligibleAfterRefresh(result: VaultReadResult): Boolean {
        return result is VaultReadResult.Empty || result is VaultReadResult.Records
    }

    fun isEligibleAfterAdminReload(reloadedOk: Boolean, state: PasswordsUiState): Boolean {
        return reloadedOk && isEligible(state)
    }
}

/**
 * Coordinates automatic App-private vault snapshots and explicit export
 * payloads around the shared v2 backup builder ([PasswordBackupExport.buildPayload]).
 * Saves are serialized and tagged so a stale state can never overwrite a newer
 * snapshot; failures leave the previous file untouched and report only the
 * error class.
 */
class PasswordVaultLocalBackupCoordinator(
    private val store: LocalBackupStore,
    private val base64: Base64TextEncoder,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val explicitExportPort: ExplicitBackupExportPort? = null
) {
    private val writeMutex = Mutex()

    @Volatile
    private var latestToken = 0L

    fun currentTimestamp(): String = PasswordBackupExport.exportTimestamp(clock)

    fun buildPayload(
        state: PasswordsUiState,
        deviceName: String,
        exportedAt: String
    ): String? {
        return PasswordBackupExport.buildPayload(
            state = state,
            deviceName = deviceName,
            exportedAt = exportedAt,
            base64 = base64
        )
    }

    fun buildLocalBackup(
        state: PasswordsUiState,
        deviceName: String,
        savedAt: String = currentTimestamp()
    ): LocalVaultBackup? {
        val payload = buildPayload(state, deviceName, savedAt) ?: return null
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
            payloadSchemaVersion = PasswordBackupJson.VERSION,
            payload = payload
        )
    }

    /** Synchronous snapshot save; returns Skipped for invalid vault states. */
    fun saveNow(
        state: PasswordsUiState,
        deviceName: String,
        savedAt: String = currentTimestamp()
    ): LocalBackupResult {
        val backup = buildLocalBackup(state, deviceName, savedAt) ?: return LocalBackupResult.Skipped
        return writeBackup(backup)
    }

    fun saveAfterRefresh(
        result: VaultReadResult,
        deviceName: String,
        savedAt: String = currentTimestamp()
    ): LocalBackupResult {
        if (!PasswordVaultLocalBackupPolicy.isEligibleAfterRefresh(result)) {
            return LocalBackupResult.Skipped
        }
        val state = PasswordVaultStateReducer.fromVaultResult(result)
        return saveNow(state, deviceName, savedAt)
    }

    fun saveAfterAdminReload(
        current: PasswordsUiState,
        opcode: Int,
        outcome: PasswordAdminOutcome,
        reloadedState: PasswordsUiState,
        reloadedOk: Boolean,
        deviceName: String,
        savedAt: String = currentTimestamp()
    ): LocalBackupResult {
        val requiresReload = outcome is PasswordAdminOutcome.Completed &&
            PasswordManagementPolicy.requiresReload(opcode, outcome.result.status)
        if (!requiresReload || !reloadedOk) {
            return LocalBackupResult.Skipped
        }
        val nextState = PasswordManagementFlow.nextVaultState(
            current = current,
            opcode = opcode,
            outcome = outcome,
            reloadedState = reloadedState
        )
        if (!PasswordVaultLocalBackupPolicy.isEligibleAfterAdminReload(true, nextState)) {
            return LocalBackupResult.Skipped
        }
        return saveNow(nextState, deviceName, savedAt)
    }

    fun loadStatus(): LocalBackupStatus {
        return when (val read = safeRead()) {
            LocalBackupReadResult.Missing -> LocalBackupStatus.None
            is LocalBackupReadResult.Loaded -> read.backup.toSavedStatus()
            is LocalBackupReadResult.Corrupt -> LocalBackupStatus.Failed(
                message = "Local backup unavailable",
                lastSaved = null
            )
        }
    }

    fun nextToken(): Long = synchronized(this) { ++latestToken }

    fun isLatestToken(token: Long): Boolean = synchronized(this) { token == latestToken }

    /**
     * Saves on [dispatcher] under a mutex. Only the most recently requested
     * token may write, so overlapping refreshes finish with the newest state
     * and older pending saves become [LocalBackupResult.Skipped].
     */
    suspend fun saveSerialized(
        token: Long,
        state: PasswordsUiState,
        deviceName: String,
        savedAt: String = currentTimestamp(),
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): LocalBackupResult {
        return withContext(dispatcher) {
            writeMutex.withLock {
                if (token != latestToken) {
                    LocalBackupResult.Skipped
                } else {
                    saveNow(state, deviceName, savedAt)
                }
            }
        }
    }

    /**
     * Explicit export path helper: builds the shared v2 payload and hands it to
     * [port]. Never touches the local snapshot store.
     */
    fun exportExplicit(
        state: PasswordsUiState,
        deviceName: String,
        fileName: String,
        exportedAt: String = currentTimestamp(),
        port: ExplicitBackupExportPort? = explicitExportPort
    ): Boolean {
        val payload = buildPayload(state, deviceName, exportedAt) ?: return false
        val targetPort = port ?: return false
        targetPort.export(payload, fileName)
        return true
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
