// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PasswordVaultLocalBackupCoordinatorTest {

    private val base64 = Base64TextEncoder { bytes ->
        Base64.getEncoder().encodeToString(bytes)
    }
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-26T13:14:15Z"), ZoneOffset.UTC)
    private val fixtureTime = "2026-12-26T13:14:15Z"

    private fun meta(): VaultMeta = buildValidMeta()

    private fun recordsState(count: Int = 2): PasswordsUiState.Records {
        val records = buildList {
            add(buildValidRecord(name = "Alpha"))
            if (count > 1) add(buildValidRecord(name = "Mail"))
        }.take(count)
        return PasswordsUiState.Records(
            meta = meta(),
            records = records,
            corruptNames = listOf("Missing", "Bad")
        )
    }

    private fun coordinator(
        store: LocalBackupStore,
        port: ExplicitBackupExportPort? = null
    ): PasswordVaultLocalBackupCoordinator {
        return PasswordVaultLocalBackupCoordinator(
            store = store,
            base64 = base64,
            clock = fixedClock,
            explicitExportPort = port
        )
    }

    private fun completed(
        opcode: Int,
        status: PasswordAdminStatus
    ): PasswordAdminOutcome = PasswordAdminOutcome.Completed(
        PasswordAdminResult(
            version = 1,
            opcode = opcode,
            status = status,
            lockoutRemainingSeconds = 0
        )
    )

    private fun saveRefresh(
        coordinator: PasswordVaultLocalBackupCoordinator,
        result: VaultReadResult,
        deviceName: String,
        savedAt: String = fixtureTime
    ): LocalBackupResult {
        val backup = coordinator.prepareRefreshBackup(result, deviceName, savedAt)
            ?: return LocalBackupResult.Skipped
        return runBlocking {
            coordinator.saveSerialized(
                token = coordinator.nextToken(),
                backup = backup,
                dispatcher = Dispatchers.Unconfined
            )
        }
    }

    private fun saveAdminReload(
        coordinator: PasswordVaultLocalBackupCoordinator,
        current: PasswordsUiState,
        opcode: Int,
        outcome: PasswordAdminOutcome,
        reloadedState: PasswordsUiState,
        reloadedOk: Boolean,
        deviceName: String,
        savedAt: String = fixtureTime
    ): LocalBackupResult {
        val backup = coordinator.prepareAdminReloadBackup(
            current = current,
            opcode = opcode,
            outcome = outcome,
            reloadedState = reloadedState,
            reloadedOk = reloadedOk,
            deviceName = deviceName,
            savedAt = savedAt
        ) ?: return LocalBackupResult.Skipped
        return runBlocking {
            coordinator.saveSerialized(
                token = coordinator.nextToken(),
                backup = backup,
                dispatcher = Dispatchers.Unconfined
            )
        }
    }

    private fun saveState(
        coordinator: PasswordVaultLocalBackupCoordinator,
        state: PasswordsUiState,
        deviceName: String,
        savedAt: String = fixtureTime
    ): LocalBackupResult {
        val result = when (state) {
            is PasswordsUiState.Empty -> VaultReadResult.Empty(state.meta)
            is PasswordsUiState.Records -> VaultReadResult.Records(
                state.meta,
                state.records,
                state.corruptNames
            )
            else -> return LocalBackupResult.Skipped
        }
        return saveRefresh(coordinator, result, deviceName, savedAt)
    }

    private fun loadStatus(
        coordinator: PasswordVaultLocalBackupCoordinator,
        token: Long = coordinator.currentToken()
    ): LocalBackupStatus? {
        return runBlocking {
            coordinator.loadStatusForToken(
                token = token,
                dispatcher = Dispatchers.Unconfined
            )
        }
    }

    @Test
    fun refreshAutoSaveSavesEmptyAndRecordsExactlyOncePerSuccess() {
        val store = TestLocalBackupStore()
        val port = RecordingExportPort()
        val coordinator = coordinator(store, port)

        val invalidResults = listOf(
            VaultReadResult.Unsupported("old firmware"),
            VaultReadResult.Uninitialized,
            VaultReadResult.Error("read failed"),
            VaultReadResult.Cancelled("cancelled")
        )
        for (result in invalidResults) {
            assertNull(
                "result=$result",
                coordinator.prepareRefreshBackup(result, "Keyboard", fixtureTime)
            )
            assertEquals(
                "result=$result",
                LocalBackupResult.Skipped,
                saveRefresh(coordinator, result, "Keyboard", fixtureTime)
            )
        }
        assertEquals(0, store.writes.size)
        assertEquals(0L, coordinator.currentToken())
        assertNull(store.current)

        val emptyResult = saveRefresh(
            coordinator,
            VaultReadResult.Empty(meta()),
            "Keyboard",
            fixtureTime
        )
        assertTrue(emptyResult is LocalBackupResult.Saved)
        assertEquals(1, store.writes.size)
        assertEquals(1L, coordinator.currentToken())
        val emptyBackup = (emptyResult as LocalBackupResult.Saved).backup
        assertEquals(0, emptyBackup.recordCount)
        assertEquals("Keyboard", emptyBackup.deviceName)
        assertEquals(fixtureTime, emptyBackup.savedAt)
        assertEquals(
            PasswordBackupExport.buildPayload(
                PasswordsUiState.Empty(meta()),
                "Keyboard",
                fixtureTime,
                base64
            ),
            emptyBackup.payload
        )

        val recordsResult = saveRefresh(
            coordinator,
            VaultReadResult.Records(
                meta = meta(),
                records = recordsState(2).records,
                corruptNames = listOf("CorruptOne", "CorruptTwo")
            ),
            "Keyboard Renamed",
            "2026-12-26T13:14:16Z"
        )
        assertTrue(recordsResult is LocalBackupResult.Saved)
        assertEquals(2, store.writes.size)
        val recordsBackup = (recordsResult as LocalBackupResult.Saved).backup
        assertEquals(2, recordsBackup.recordCount)
        assertEquals(
            PasswordBackupExport.buildPayload(
                recordsState(2),
                "Keyboard Renamed",
                "2026-12-26T13:14:16Z",
                base64
            ),
            recordsBackup.payload
        )
        assertTrue(recordsBackup.payload.contains("\"name\": \"Alpha\""))
        assertTrue(recordsBackup.payload.contains("\"name\": \"Mail\""))
        assertFalse(recordsBackup.payload.contains("CorruptOne"))
        assertFalse(recordsBackup.payload.contains("CorruptTwo"))

        // Default automatic path never touches the explicit SAF/export port.
        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun invalidVaultStatesAreSkippedWithoutStoreOrExporterCalls() {
        val store = TestLocalBackupStore()
        val port = RecordingExportPort()
        val coordinator = coordinator(store, port)
        val states = listOf(
            PasswordsUiState.Disconnected("Disconnected"),
            PasswordsUiState.Idle,
            PasswordsUiState.Loading,
            PasswordsUiState.Unsupported,
            PasswordsUiState.Uninitialized,
            PasswordsUiState.Error("error")
        )
        for (state in states) {
            assertFalse("state=$state", PasswordVaultLocalBackupPolicy.isEligible(state))
            assertEquals(
                "state=$state",
                LocalBackupResult.Skipped,
                saveState(coordinator, state, "Keyboard", fixtureTime)
            )
        }
        assertEquals(0, store.writes.size)
        assertEquals(0L, coordinator.currentToken())
        assertNull(store.current)
        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun adminReloadAutoSavesOnlyValidReloadedStates() {
        val store = TestLocalBackupStore()
        val port = RecordingExportPort()
        val coordinator = coordinator(store, port)
        val current = PasswordsUiState.Records(meta(), recordsState(1).records, emptyList())
        val okAdd = completed(PasswordAdminOpcodes.ADD, PasswordAdminStatus.OK)

        val saved = saveAdminReload(
            coordinator,
            current = current,
            opcode = PasswordAdminOpcodes.ADD,
            outcome = okAdd,
            reloadedState = recordsState(2),
            reloadedOk = true,
            deviceName = "Keyboard",
            savedAt = fixtureTime
        )
        assertTrue(saved is LocalBackupResult.Saved)
        assertEquals(1, store.writes.size)
        assertEquals(1L, coordinator.currentToken())
        assertEquals(2, store.current!!.recordCount)

        val beforeFailedReload = store.current
        val failedReload = saveAdminReload(
            coordinator,
            current = recordsState(2),
            opcode = PasswordAdminOpcodes.UPDATE,
            outcome = completed(PasswordAdminOpcodes.UPDATE, PasswordAdminStatus.OK),
            reloadedState = PasswordsUiState.Error("reload failed"),
            reloadedOk = false,
            deviceName = "Keyboard",
            savedAt = "2026-12-26T13:14:16Z"
        )
        assertEquals(LocalBackupResult.Skipped, failedReload)
        assertEquals(beforeFailedReload, store.current)
        assertEquals(1, store.writes.size)
        assertEquals(1L, coordinator.currentToken())

        val failedReloadWithValidState = saveAdminReload(
            coordinator,
            current = recordsState(2),
            opcode = PasswordAdminOpcodes.ADD,
            outcome = okAdd,
            reloadedState = PasswordsUiState.Empty(meta()),
            reloadedOk = false,
            deviceName = "Keyboard",
            savedAt = "2026-12-26T13:14:17Z"
        )
        assertEquals(LocalBackupResult.Skipped, failedReloadWithValidState)
        assertEquals(1, store.writes.size)
        assertEquals(1L, coordinator.currentToken())

        // Non-reloadable outcomes do not save even if the current state is valid.
        val badAuth = saveAdminReload(
            coordinator,
            current = recordsState(2),
            opcode = PasswordAdminOpcodes.ADD,
            outcome = completed(PasswordAdminOpcodes.ADD, PasswordAdminStatus.BAD_AUTH),
            reloadedState = recordsState(1),
            reloadedOk = true,
            deviceName = "Keyboard",
            savedAt = "2026-12-26T13:14:18Z"
        )
        assertEquals(LocalBackupResult.Skipped, badAuth)
        assertEquals(1, store.writes.size)
        assertEquals(1L, coordinator.currentToken())

        // SETUP ALREADY_INITIALIZED reloads and saves the reloaded valid state.
        val setupReload = saveAdminReload(
            coordinator,
            current = PasswordsUiState.Uninitialized,
            opcode = PasswordAdminOpcodes.SETUP,
            outcome = completed(
                PasswordAdminOpcodes.SETUP,
                PasswordAdminStatus.ALREADY_INITIALIZED
            ),
            reloadedState = PasswordsUiState.Empty(meta()),
            reloadedOk = true,
            deviceName = "Keyboard",
            savedAt = "2026-12-26T13:14:19Z"
        )
        assertTrue(setupReload is LocalBackupResult.Saved)
        assertEquals(2, store.writes.size)
        assertEquals(2L, coordinator.currentToken())
        assertEquals(0, store.current!!.recordCount)
        assertEquals("2026-12-26T13:14:19Z", store.current!!.savedAt)

        // Uninitialized reload is a valid read but not a snapshot-worthy state.
        val uninitializedReload = saveAdminReload(
            coordinator,
            current = PasswordsUiState.Empty(meta()),
            opcode = PasswordAdminOpcodes.ADD,
            outcome = okAdd,
            reloadedState = PasswordsUiState.Uninitialized,
            reloadedOk = true,
            deviceName = "Keyboard",
            savedAt = "2026-12-26T13:14:20Z"
        )
        assertEquals(LocalBackupResult.Skipped, uninitializedReload)
        assertEquals(2, store.writes.size)
        assertEquals(2L, coordinator.currentToken())

        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun explicitExportUsesSharedBuilderAndDoesNotAlterLocalSnapshot() {
        val store = TestLocalBackupStore()
        val port = RecordingExportPort()
        val coordinator = coordinator(store)
        val state = recordsState(2)
        val saved = saveRefresh(
            coordinator,
            VaultReadResult.Records(meta(), state.records, state.corruptNames),
            "Keyboard",
            fixtureTime
        )
        assertTrue(saved is LocalBackupResult.Saved)
        val snapshotBefore = store.current
        val writeCountBefore = store.writes.size

        val exported = coordinator.exportExplicit(
            state = state,
            deviceName = "Keyboard",
            fileName = "esp32-keyboard-password-backup-20261226-131415.json",
            exportedAt = fixtureTime,
            port = port
        )
        assertTrue(exported)
        assertEquals(1, port.calls.size)
        val call = port.calls.single()
        assertEquals("esp32-keyboard-password-backup-20261226-131415.json", call.fileName)
        assertEquals(snapshotBefore!!.payload, call.payload)
        assertEquals(
            PasswordBackupExport.buildPayload(state, "Keyboard", fixtureTime, base64),
            call.payload
        )
        assertEquals(snapshotBefore, store.current)
        assertEquals(writeCountBefore, store.writes.size)

        val invalidState = PasswordsUiState.Error("bad")
        assertFalse(coordinator.canExport(invalidState))
        assertFalse(
            coordinator.exportExplicit(
                state = invalidState,
                deviceName = "Keyboard",
                fileName = "backup.json",
                exportedAt = fixtureTime,
                port = port
            )
        )
        assertEquals(1, port.calls.size)

        // Failing export port propagates to the production caller, which logs
        // only the exception class and keeps the local snapshot untouched.
        val exportSecret = "ExportSecret_31"
        val failingPort = ExplicitBackupExportPort { _, _ ->
            throw IOException("export failed secret:$exportSecret")
        }
        var failure: IOException? = null
        try {
            coordinator.exportExplicit(
                state = state,
                deviceName = "Keyboard",
                fileName = "backup.json",
                exportedAt = fixtureTime,
                port = failingPort
            )
            fail("Expected export failure")
        } catch (e: IOException) {
            failure = e
        }
        assertNotNull(failure)
        assertEquals("IOException", failure!!.javaClass.simpleName)
        val logMessage = LocalBackupFailureLog.exportMessage(failure.javaClass.simpleName)
        assertTrue(logMessage.contains("IOException"))
        assertFalse(logMessage.contains(exportSecret))
        assertEquals(snapshotBefore, store.current)
        assertEquals(writeCountBefore, store.writes.size)
    }

    @Test
    fun saveFailurePreservesPreviousSnapshotStatusAndPreviousSavedInfo() {
        val store = TestLocalBackupStore()
        val coordinator = coordinator(store)
        val savedA = saveRefresh(
            coordinator,
            VaultReadResult.Empty(meta()),
            "DeviceOne",
            "2026-12-26T13:14:15Z"
        ) as LocalBackupResult.Saved
        val statusA = LocalBackupStatusReducer.apply(LocalBackupStatus.None, savedA)
        assertEquals(
            LocalBackupStatus.Saved("2026-12-26T13:14:15Z", 0, "DeviceOne"),
            statusA
        )

        val errorSentinel = "ErrorSecret_42"
        store.failWrite = IOException("injected failure secret:$errorSentinel")
        val failedResult = saveRefresh(
            coordinator,
            VaultReadResult.Records(
                meta = meta(),
                records = recordsState(2).records,
                corruptNames = emptyList()
            ),
            "DeviceTwo",
            "2026-12-26T13:14:16Z"
        )
        assertTrue(failedResult is LocalBackupResult.Failed)
        val failed = failedResult as LocalBackupResult.Failed
        assertEquals("IOException", failed.errorClassName)
        assertEquals(savedA.backup, failed.previous)
        assertEquals(savedA.backup, store.current)
        assertFalse(failed.toString().contains(errorSentinel))
        val failureLog = LocalBackupFailureLog.message(failed)
        assertEquals("Local password backup failed: IOException", failureLog)
        assertFalse(failureLog.contains(errorSentinel))

        val failedStatus = LocalBackupStatusReducer.apply(statusA, failed)
        assertEquals(
            LocalBackupStatus.Failed(
                "Local backup failed; previous backup kept",
                LocalBackupStatus.Saved("2026-12-26T13:14:15Z", 0, "DeviceOne")
            ),
            failedStatus
        )
        val text = LocalBackupStatusFormatter.format(failedStatus)
        assertTrue(text.isError)
        assertEquals("Local backup failed; previous backup kept", text.message)
        assertTrue(text.lastSavedMessage!!.contains("0 records"))
        assertTrue(text.lastSavedMessage!!.contains("2026-12-26T13:14:15Z"))
        assertFalse(text.toString().contains(errorSentinel))
        assertFalse(failedStatus.toString().contains(errorSentinel))

        // Subsequent success replaces the failure status normally.
        store.failWrite = null
        val savedB = saveRefresh(
            coordinator,
            VaultReadResult.Records(meta(), recordsState(1).records, emptyList()),
            "DeviceTwo",
            "2026-12-26T13:14:17Z"
        )
        assertTrue(savedB is LocalBackupResult.Saved)
        val statusB = LocalBackupStatusReducer.apply(failedStatus, savedB)
        assertEquals(
            LocalBackupStatus.Saved("2026-12-26T13:14:17Z", 1, "DeviceTwo"),
            statusB
        )
    }

    @Test
    fun rapidRefreshOrderingLastScheduledStateWinsAndStaleSavesSkip() = runBlocking {
        val store = GatedLocalBackupStore()
        store.gateFirstWrite = true
        val coordinator = coordinator(store)
        val backupA = coordinator.prepareRefreshBackup(
            VaultReadResult.Records(meta(), recordsState(1).records, emptyList()),
            "Keyboard",
            "2026-12-26T13:14:15Z"
        )!!
        val backupB = coordinator.prepareRefreshBackup(
            VaultReadResult.Records(meta(), recordsState(2).records, emptyList()),
            "Keyboard",
            "2026-12-26T13:14:16Z"
        )!!

        val tokenA = coordinator.nextToken()
        val jobA = async(Dispatchers.Default) {
            coordinator.saveSerialized(
                token = tokenA,
                backup = backupA,
                dispatcher = Dispatchers.Default
            )
        }
        assertTrue("first write did not start", store.awaitFirstWriteEntered())
        val tokenB = coordinator.nextToken()
        val jobB = async(Dispatchers.Default) {
            coordinator.saveSerialized(
                token = tokenB,
                backup = backupB,
                dispatcher = Dispatchers.Default
            )
        }
        store.releaseFirstWrite()
        val resultA = jobA.await()
        val resultB = jobB.await()
        assertTrue(resultA is LocalBackupResult.Saved)
        assertTrue(resultB is LocalBackupResult.Saved)
        val finalBackup = (store.read() as LocalBackupReadResult.Loaded).backup
        assertEquals("2026-12-26T13:14:16Z", finalBackup.savedAt)
        assertEquals(2, finalBackup.recordCount)

        // A stale token that reaches the coordinator after a newer save is skipped.
        val freshStore = TestLocalBackupStore()
        val freshCoordinator = coordinator(freshStore)
        val oldToken = freshCoordinator.nextToken()
        val newToken = freshCoordinator.nextToken()
        val newResult = freshCoordinator.saveSerialized(
            token = newToken,
            backup = backupB,
            dispatcher = Dispatchers.Unconfined
        )
        val staleResult = freshCoordinator.saveSerialized(
            token = oldToken,
            backup = backupA,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(newResult is LocalBackupResult.Saved)
        assertEquals(LocalBackupResult.Skipped, staleResult)
        assertEquals("2026-12-26T13:14:16Z", freshStore.current!!.savedAt)
        assertEquals(1, freshStore.writes.size)

        // A failure after a success keeps the successful snapshot.
        val failStore = TestLocalBackupStore()
        val failCoordinator = coordinator(failStore)
        failCoordinator.saveSerialized(
            token = failCoordinator.nextToken(),
            backup = backupA,
            dispatcher = Dispatchers.Unconfined
        )
        failStore.failWrite = IOException("injected failure secret:ErrorSecret_42")
        val failed = failCoordinator.saveSerialized(
            token = failCoordinator.nextToken(),
            backup = backupB,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(failed is LocalBackupResult.Failed)
        assertEquals("2026-12-26T13:14:15Z", failStore.current!!.savedAt)
        assertEquals(1, failStore.current!!.recordCount)
    }

    @Test
    fun repeatedFailureWithoutPreviousReadPreservesLastSaved() {
        val savedA = LocalBackupStatus.Saved("2026-12-26T13:14:15Z", 3, "Keyboard")
        val failWithoutPrevious = LocalBackupResult.Failed("IOException", null)

        val first = LocalBackupStatusReducer.apply(savedA, failWithoutPrevious)
        assertTrue(first is LocalBackupStatus.Failed)
        val firstFailed = first as LocalBackupStatus.Failed
        assertEquals("Local backup failed; previous backup kept", firstFailed.message)
        assertEquals(savedA, firstFailed.lastSaved)

        val second = LocalBackupStatusReducer.apply(first, failWithoutPrevious)
        assertEquals(first, second)

        assertEquals(
            LocalBackupStatus.Failed("Local backup failed", null),
            LocalBackupStatusReducer.apply(LocalBackupStatus.None, failWithoutPrevious)
        )
        assertEquals(
            LocalBackupStatus.Failed("Local backup failed", null),
            LocalBackupStatusReducer.apply(
                LocalBackupStatus.Failed("Local backup unavailable", null),
                failWithoutPrevious
            )
        )

        val store = TestLocalBackupStore()
        val coordinator = coordinator(store)
        val backupB = coordinator.prepareRefreshBackup(
            VaultReadResult.Empty(meta()),
            "DeviceB",
            fixtureTime
        )!!
        val withPrevious = LocalBackupResult.Failed("IOException", backupB)
        assertEquals(
            LocalBackupStatus.Failed(
                "Local backup failed; previous backup kept",
                LocalBackupStatus.Saved(fixtureTime, 0, "DeviceB")
            ),
            LocalBackupStatusReducer.apply(savedA, withPrevious)
        )
    }

    @Test
    fun statusLoadIsGuardedAgainstNewerSavesAndFailureKeepsPreviousInfo() = runBlocking {
        val store = TestLocalBackupStore()
        val coordinator = coordinator(store)
        val backupA = coordinator.prepareRefreshBackup(
            VaultReadResult.Empty(meta()),
            "DeviceOne",
            fixtureTime
        )!!
        coordinator.saveSerialized(
            token = coordinator.nextToken(),
            backup = backupA,
            dispatcher = Dispatchers.Unconfined
        )

        val loadToken = coordinator.currentToken()
        store.gateNextRead = true
        val loadJob = async(Dispatchers.Default) {
            coordinator.loadStatusForToken(loadToken, Dispatchers.Default)
        }
        assertTrue("load read did not start", store.readEntered.await(5, TimeUnit.SECONDS))
        val saveToken = coordinator.nextToken() // newer save requested while load is in flight
        store.releaseRead.countDown()
        assertNull(loadJob.await())

        val backupB = coordinator.prepareRefreshBackup(
            VaultReadResult.Records(
                meta = meta(),
                records = recordsState(2).records,
                corruptNames = emptyList()
            ),
            "DeviceTwo",
            "2026-12-26T13:14:16Z"
        )!!
        val savedB = coordinator.saveSerialized(
            token = saveToken,
            backup = backupB,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(savedB is LocalBackupResult.Saved)
        assertEquals(
            LocalBackupStatus.Saved("2026-12-26T13:14:16Z", 2, "DeviceTwo"),
            coordinator.loadStatusForToken(coordinator.currentToken(), Dispatchers.Unconfined)
        )

        // Failure before the initial load completes supplies previous snapshot info.
        store.failWrite = IOException("secret:ErrorSecret_42")
        val failToken = coordinator.nextToken()
        val backupC = coordinator.prepareRefreshBackup(
            VaultReadResult.Empty(meta()),
            "DeviceThree",
            "2026-12-26T13:14:17Z"
        )!!
        val failed = coordinator.saveSerialized(
            token = failToken,
            backup = backupC,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(failed is LocalBackupResult.Failed)
        assertEquals(
            LocalBackupStatus.Failed(
                "Local backup failed; previous backup kept",
                LocalBackupStatus.Saved("2026-12-26T13:14:16Z", 2, "DeviceTwo")
            ),
            LocalBackupStatusReducer.apply(LocalBackupStatus.None, failed)
        )
    }

    @Test
    fun statusFormattingAndPersistentStatusLoad() = runBlocking {
        assertEquals(
            LocalBackupStatusText("No local backup yet"),
            LocalBackupStatusFormatter.format(LocalBackupStatus.None)
        )
        val saved = LocalBackupStatus.Saved("2026-12-26T13:14:15Z", 3, "Keyboard")
        val savedText = LocalBackupStatusFormatter.format(saved)
        assertEquals(
            "Local backup saved · 3 records · 2026-12-26T13:14:15Z",
            savedText.message
        )
        assertFalse(savedText.isError)
        assertNull(savedText.lastSavedMessage)
        assertEquals(
            "Local backup saved · 1 record · 2026-12-26T13:14:15Z",
            LocalBackupStatusFormatter.format(
                LocalBackupStatus.Saved("2026-12-26T13:14:15Z", 1, "Keyboard")
            ).message
        )
        val failedNoPrevious = LocalBackupStatusFormatter.format(
            LocalBackupStatus.Failed("Local backup failed", null)
        )
        assertTrue(failedNoPrevious.isError)
        assertEquals("Local backup failed", failedNoPrevious.message)
        assertNull(failedNoPrevious.lastSavedMessage)

        val store = TestLocalBackupStore()
        val coordinator = coordinator(store)
        assertEquals(
            LocalBackupStatus.None,
            coordinator.loadStatusForToken(coordinator.currentToken(), Dispatchers.Unconfined)
        )
        val backup = coordinator.prepareRefreshBackup(
            VaultReadResult.Records(meta(), recordsState(2).records, emptyList()),
            "Keyboard",
            fixtureTime
        )!!
        coordinator.saveSerialized(
            token = coordinator.nextToken(),
            backup = backup,
            dispatcher = Dispatchers.Unconfined
        )
        assertEquals(
            LocalBackupStatus.Saved(fixtureTime, 2, "Keyboard"),
            coordinator.loadStatusForToken(coordinator.currentToken(), Dispatchers.Unconfined)
        )
        val staleToken = coordinator.currentToken()
        coordinator.nextToken()
        assertNull(coordinator.loadStatusForToken(staleToken, Dispatchers.Unconfined))

        store.current = null
        store.corruptRead = true
        assertEquals(
            LocalBackupStatus.Failed("Local backup unavailable", null),
            coordinator.loadStatusForToken(coordinator.currentToken(), Dispatchers.Unconfined)
        )

        val current = LocalBackupStatus.Saved(fixtureTime, 2, "Keyboard")
        assertEquals(current, LocalBackupStatusReducer.apply(current, LocalBackupResult.Skipped))
    }

    private class TestLocalBackupStore : LocalBackupStore {
        @Volatile
        var current: LocalVaultBackup? = null
        var failWrite: Exception? = null
        var corruptRead: Boolean = false
        @Volatile
        var gateNextRead: Boolean = false
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val writes = mutableListOf<LocalVaultBackup>()

        override fun write(backup: LocalVaultBackup) {
            writes.add(backup)
            failWrite?.let { throw it }
            current = backup
        }

        override fun read(): LocalBackupReadResult {
            if (gateNextRead) {
                gateNextRead = false
                readEntered.countDown()
                releaseRead.await(5, TimeUnit.SECONDS)
            }
            if (corruptRead) return LocalBackupReadResult.Corrupt("corrupt snapshot")
            val snapshot = current ?: return LocalBackupReadResult.Missing
            return LocalBackupReadResult.Loaded(snapshot)
        }
    }

    private class GatedLocalBackupStore : LocalBackupStore {
        private val stateLock = Any()
        private val gateLock = Any()
        private var current: LocalVaultBackup? = null
        private var firstGateUsed = false
        @Volatile
        var gateFirstWrite = false
        private val firstWriteEntered = CountDownLatch(1)
        private val releaseFirstWrite = CountDownLatch(1)

        fun awaitFirstWriteEntered(): Boolean {
            return firstWriteEntered.await(5, TimeUnit.SECONDS)
        }

        fun releaseFirstWrite() {
            releaseFirstWrite.countDown()
        }

        override fun write(backup: LocalVaultBackup) {
            val shouldGate = synchronized(gateLock) {
                if (gateFirstWrite && !firstGateUsed) {
                    firstGateUsed = true
                    true
                } else {
                    false
                }
            }
            if (shouldGate) {
                firstWriteEntered.countDown()
                releaseFirstWrite.await(5, TimeUnit.SECONDS)
            }
            synchronized(stateLock) {
                current = backup
            }
        }

        override fun read(): LocalBackupReadResult {
            return synchronized(stateLock) {
                current?.let { LocalBackupReadResult.Loaded(it) }
                    ?: LocalBackupReadResult.Missing
            }
        }
    }

    private data class ExportCall(val payload: String, val fileName: String)

    private class RecordingExportPort : ExplicitBackupExportPort {
        val calls = mutableListOf<ExportCall>()
        override fun export(payload: String, fileName: String) {
            calls.add(ExportCall(payload, fileName))
        }
    }
}
