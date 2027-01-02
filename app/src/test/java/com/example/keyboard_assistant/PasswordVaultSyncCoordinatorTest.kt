// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.Executors

class PasswordVaultSyncCoordinatorTest {

    private val base64 = Base64TextEncoder { bytes ->
        Base64.getEncoder().encodeToString(bytes)
    }
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-26T13:14:15Z"), ZoneOffset.UTC)
    private val fixedTime = "2026-12-26T13:14:15Z"
    private val addressA = "AA:BB:CC:DD:EE:FF"
    private val addressB = "11:22:33:44:55:66"
    private val addressC = "22:33:44:55:66:77"
    private val roots = mutableListOf<File>()

    @After
    fun cleanup() {
        roots.forEach { it.deleteRecursively() }
    }

    private fun newRoot(): File {
        val root = File(Files.createTempDirectory("ka-vault-sync-test").toFile(), "app-private")
        roots.add(root.parentFile)
        return root
    }

    private fun coordinator(
        root: File,
        cacheOps: LocalBackupFileOps = DefaultLocalBackupFileOps
    ): PasswordVaultSyncCoordinator {
        return PasswordVaultSyncCoordinator(
            cacheStore = PasswordVaultCacheStore(root, fileOps = cacheOps),
            legacyStore = PasswordBackupLocalStore(root),
            base64 = base64,
            clock = fixedClock
        )
    }

    private fun parsedV3(
        revision: ULong,
        device: String = "BackupDevice",
        recordName: String = "Imported"
    ): ParsedPasswordBackup {
        val json = PasswordBackupJson.build(
            vaultMeta = buildValidMeta(),
            records = listOf(buildValidRecord(recordName)),
            deviceName = device,
            exportedAt = "2026-12-26T13:14:15Z",
            vaultRevision = revision,
            base64 = base64
        )
        return PasswordBackupParser.parse(json)
    }

    private fun parsedV2(device: String = "LegacyBackup"): ParsedPasswordBackup {
        val json = PasswordBackupJson.buildLegacyV2(
            vaultMeta = buildValidMeta(),
            records = listOf(buildValidRecord("LegacyRec")),
            deviceName = device,
            exportedAt = "2026-12-26T13:14:15Z",
            base64 = base64
        )
        return PasswordBackupParser.parse(json)
    }

    private fun writeLegacySnapshot(root: File) {
        val meta = buildValidMeta()
        val records = listOf(buildValidRecord("Alpha"), buildValidRecord("Mail"))
        val payload = PasswordBackupJson.buildLegacyV2(
            meta, records, "Legacy Device", fixedTime, base64
        )
        PasswordBackupLocalStore(root).write(
            LocalVaultBackup(
                localSnapshotSchema = LocalVaultBackup.SCHEMA_VERSION,
                savedAt = fixedTime,
                recordCount = records.size,
                deviceName = "Legacy Device",
                payloadSchemaVersion = PasswordBackupJson.LEGACY_VERSION,
                payload = payload
            )
        )
    }

    private class RecordingExportPort : ExplicitBackupExportPort {
        val calls = mutableListOf<Pair<String, String>>()
        override fun export(payload: String, fileName: String) {
            calls.add(payload to fileName)
        }
    }

    @Test
    fun keyboardDownloadInitializesReplacesAndIsolatesAddresses() = runBlocking {
        val root = newRoot()
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val meta = buildValidMeta()
        val records = listOf(buildValidRecord("Alpha"))

        val first = coordinator.replaceCacheFromKeyboard(
            address = addressA.lowercase(),
            revision = 5UL,
            deviceName = "KB A",
            meta = meta,
            records = records,
            savedAt = fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(first is VaultCacheOperationResult.Saved)
        val firstEntry = (first as VaultCacheOperationResult.Saved).entry
        assertEquals(addressA, firstEntry.address)
        assertEquals(5UL, firstEntry.localRevision)
        assertFalse(firstEntry.localChangePending)
        assertEquals("KB A", firstEntry.deviceName)
        assertEquals(fixedTime, firstEntry.savedAt)
        assertArrayEquals(meta.raw, firstEntry.meta.raw)
        assertEquals(VaultCacheReadResult.Loaded(firstEntry), cacheStore.read(addressA))
        assertEquals(VaultCacheReadResult.Missing, cacheStore.read(addressB))

        val second = coordinator.replaceCacheFromKeyboard(
            address = addressA,
            revision = 8UL,
            deviceName = "KB A v2",
            meta = meta,
            records = listOf(buildValidRecord("Mail")),
            savedAt = "2026-12-26T13:14:16Z",
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(second is VaultCacheOperationResult.Saved)
        val secondEntry = (second as VaultCacheOperationResult.Saved).entry
        assertEquals(8UL, secondEntry.localRevision)
        assertFalse(secondEntry.localChangePending)
        assertEquals("Mail", secondEntry.records.single().name)
        assertEquals(VaultCacheReadResult.Loaded(secondEntry), cacheStore.read(addressA))

        val other = coordinator.replaceCacheFromKeyboard(
            address = addressB,
            revision = 2UL,
            deviceName = "KB B",
            meta = meta,
            records = emptyList(),
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(other is VaultCacheOperationResult.Saved)
        assertEquals(
            VaultCacheReadResult.Loaded((other as VaultCacheOperationResult.Saved).entry),
            cacheStore.read(addressB)
        )
        assertEquals(VaultCacheReadResult.Loaded(secondEntry), cacheStore.read(addressA))

        val rejectedAddress = coordinator.replaceCacheFromKeyboard(
            address = "bad",
            revision = 1UL,
            deviceName = "Bad",
            meta = meta,
            records = emptyList(),
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(rejectedAddress is VaultCacheOperationResult.Rejected)

        val mismatchedRecord = VaultRecordParser.parse(buildRecordBytes(name = "Other"))
        val rejectedData = coordinator.replaceCacheFromKeyboard(
            address = addressA,
            revision = 9UL,
            deviceName = "KB",
            meta = meta,
            records = listOf(mismatchedRecord.copy(name = "Alpha")),
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(rejectedData is VaultCacheOperationResult.Rejected)

        // Atomic failure preserves the previous cache entry byte-for-byte.
        val file = PasswordVaultCacheStore(root).entryFile(addressA)
        val previousBytes = file.readBytes()
        val failingCoordinator = coordinator(root, FailingOps(failWrite = false, failReplace = true))
        val failed = failingCoordinator.replaceCacheFromKeyboard(
            address = addressA,
            revision = 99UL,
            deviceName = "KB A new",
            meta = meta,
            records = emptyList(),
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(failed is VaultCacheOperationResult.Failed)
        val failedResult = failed as VaultCacheOperationResult.Failed
        assertEquals("IOException", failedResult.errorClassName)
        assertEquals(secondEntry, failedResult.previous)
        assertArrayEquals(previousBytes, file.readBytes())
        assertEquals(VaultCacheReadResult.Loaded(secondEntry), cacheStore.read(addressA))
        assertEquals(
            listOf("AA-BB-CC-DD-EE-FF.json", "11-22-33-44-55-66.json").sorted(),
            File(root, PasswordVaultCacheStore.CACHE_DIR_NAME).list()!!.toList().sorted()
        )
    }

    @Test
    fun importUsesOldLocalRevisionPlusOneAndPendingAcceptedClearsPending() = runBlocking {
        val root = newRoot()
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val meta = buildValidMeta()
        val records = listOf(buildValidRecord("Alpha"))

        coordinator.replaceCacheFromKeyboard(
            addressA, 10UL, "KB A", meta, records, fixedTime, dispatcher = Dispatchers.Unconfined
        )
        coordinator.replaceCacheFromKeyboard(
            addressB, 10UL, "KB B", meta, records, fixedTime, dispatcher = Dispatchers.Unconfined
        )

        val v3Rev5 = parsedV3(5UL, device = "JSON Five")
        val applied5 = coordinator.importBackup(
            address = addressA,
            backup = v3Rev5,
            gate = ImportGateResult.allowed(),
            savedAt = "2026-12-26T13:14:16Z",
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(applied5 is VaultCacheOperationResult.Saved)
        val entry5 = (applied5 as VaultCacheOperationResult.Saved).entry
        assertEquals(11UL, entry5.localRevision) // A_old + 1, not JSON revision + 1
        assertTrue(entry5.localChangePending)
        assertEquals("JSON Five", entry5.deviceName)
        assertArrayEquals(v3Rev5.meta.raw, entry5.meta.raw)
        assertArrayEquals(v3Rev5.records[0].rawRecord, entry5.records[0].rawRecord)
        assertEquals(VaultCacheReadResult.Loaded(entry5), cacheStore.read(addressA))

        val v3Rev20 = parsedV3(20UL, device = "JSON Twenty")
        val applied20 = coordinator.importBackup(
            address = addressB,
            backup = v3Rev20,
            gate = ImportGateResult.allowed(),
            savedAt = "2026-12-26T13:14:16Z",
            dispatcher = Dispatchers.Unconfined
        )
        assertEquals(
            11UL,
            (applied20 as VaultCacheOperationResult.Saved).entry.localRevision
        )
        assertFalse(applied20.entry.localRevision == 21UL)

        val legacyV2 = parsedV2()
        assertNull(legacyV2.sourceRevision)
        val legacyApplied = coordinator.importBackup(
            address = addressA,
            backup = legacyV2,
            gate = ImportGateResult.allowed(),
            savedAt = "2026-12-26T13:14:17Z",
            dispatcher = Dispatchers.Unconfined
        )
        val entry12 = (legacyApplied as VaultCacheOperationResult.Saved).entry
        assertEquals(12UL, entry12.localRevision)
        assertTrue(entry12.localChangePending)
        assertArrayEquals(legacyV2.meta.raw, entry12.meta.raw)

        // Wrong accepted revision must not clear pending or change A.
        val wrongAccept = coordinator.markAcceptedByKeyboard(
            addressA, 11UL, Dispatchers.Unconfined
        )
        assertTrue(wrongAccept is VaultCacheOperationResult.Rejected)
        assertEquals(VaultCacheReadResult.Loaded(entry12), cacheStore.read(addressA))

        val accepted = coordinator.markAcceptedByKeyboard(
            addressA, 12UL, Dispatchers.Unconfined
        )
        assertTrue(accepted is VaultCacheOperationResult.Saved)
        val acceptedEntry = (accepted as VaultCacheOperationResult.Saved).entry
        assertEquals(12UL, acceptedEntry.localRevision)
        assertFalse(acceptedEntry.localChangePending)
        assertEquals(VaultCacheReadResult.Loaded(acceptedEntry), cacheStore.read(addressA))

        val pending = coordinator.markLocalChangePending(addressA, Dispatchers.Unconfined)
        assertTrue(pending is VaultCacheOperationResult.Saved)
        assertTrue((pending as VaultCacheOperationResult.Saved).entry.localChangePending)
        assertEquals(12UL, pending.entry.localRevision)

        // No candidate cache -> no fallback creation.
        val missingImport = coordinator.importBackup(
            address = addressC,
            backup = parsedV3(3UL),
            gate = ImportGateResult.allowed(),
            savedAt = fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        assertEquals(VaultCacheOperationResult.NoLocalCache, missingImport)
        assertEquals(
            VaultCacheOperationResult.NoLocalCache,
            coordinator.markLocalChangePending(addressC, Dispatchers.Unconfined)
        )
        assertEquals(VaultCacheReadResult.Missing, cacheStore.read(addressC))
        assertFalse(PasswordVaultCacheStore(root).entryFile(addressC).exists())

        // Concurrent imports are serialized by the coordinator mutex (no lost increment).
        coordinator.replaceCacheFromKeyboard(
            addressC, 20UL, "KB C", meta, records, fixedTime, dispatcher = Dispatchers.Unconfined
        )
        val parsedConcurrent = parsedV3(1UL, device = "Concurrent")
        val job1 = async(Dispatchers.Default) {
            coordinator.importBackup(
                address = addressC,
                backup = parsedConcurrent,
                gate = ImportGateResult.allowed(),
                savedAt = fixedTime
            )
        }
        val job2 = async(Dispatchers.Default) {
            coordinator.importBackup(
                address = addressC,
                backup = parsedConcurrent,
                gate = ImportGateResult.allowed(),
                savedAt = fixedTime
            )
        }
        val results = listOf(job1.await(), job2.await())
        assertTrue(results.all { it is VaultCacheOperationResult.Saved })
        val finalEntry = (cacheStore.read(addressC) as VaultCacheReadResult.Loaded).entry
        assertEquals(22UL, finalEntry.localRevision)
        assertTrue(finalEntry.localChangePending)
    }

    @Test
    fun exportV3FromCachePreservesRevisionPendingAndDoesNotModifyCache() = runBlocking {
        val root = newRoot()
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val meta = buildValidMeta()
        val records = listOf(buildValidRecord("Alpha"), buildValidRecord("Mail"))
        coordinator.replaceCacheFromKeyboard(
            addressA, 7UL, "Keyboard", meta, records, fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        coordinator.markLocalChangePending(addressA, Dispatchers.Unconfined)
        val entryBefore = (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry
        assertTrue(entryBefore.localChangePending)
        val file = cacheStore.entryFile(addressA)
        val fileBefore = file.readBytes()

        val port = RecordingExportPort()
        val result = coordinator.exportExplicit(
            address = addressA,
            fileName = "backup.json",
            exportedAt = "2026-12-26T13:14:20Z",
            port = port,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(result is VaultBackupExportResult.Exported)
        assertEquals(1, port.calls.size)
        assertEquals("backup.json", port.calls[0].second)
        val payload = port.calls[0].first
        val parsed = PasswordBackupParser.parse(payload)
        assertEquals(3, parsed.schemaVersion)
        assertEquals(7UL, parsed.sourceRevision)
        assertEquals("Keyboard", parsed.deviceName)
        assertEquals("2026-12-26T13:14:20Z", parsed.exportedAt)
        assertArrayEquals(meta.raw, parsed.meta.raw)
        assertEquals(records.map { it.name }, parsed.records.map { it.name })
        assertArrayEquals(records[1].rawRecord, parsed.records[1].rawRecord)
        // Pending export does not bump A, clear pending or rewrite the cache.
        assertEquals(entryBefore, (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry)
        assertArrayEquals(fileBefore, file.readBytes())

        // No cache -> no port call.
        val missingPort = RecordingExportPort()
        assertEquals(
            VaultBackupExportResult.NoCache,
            coordinator.exportExplicit(
                addressB, "backup.json", port = missingPort, dispatcher = Dispatchers.Unconfined
            )
        )
        assertTrue(missingPort.calls.isEmpty())

        // Corrupt cache is unreadable, not exported.
        val corruptFile = cacheStore.entryFile(addressB)
        corruptFile.parentFile?.mkdirs()
        corruptFile.writeText("corrupt")
        assertEquals(
            VaultBackupExportResult.Unreadable("Local cache is corrupt"),
            coordinator.buildExportPayload(addressB, fixedTime, Dispatchers.Unconfined)
        )
        assertEquals(
            ExportGateReason.CACHE_UNREADABLE,
            PasswordVaultExportGate.evaluate(
                ExportGateInput(VaultCacheReadResult.Corrupt("bad"), firmwareUnsupported = false)
            ).reason
        )

        // Failing export port reports only the exception class and leaves cache intact.
        val secret = "ExportSecret_99"
        val failingPort = ExplicitBackupExportPort { _, _ ->
            throw IOException("failed $secret")
        }
        val failed = coordinator.exportExplicit(
            addressA, "backup.json", fixedTime, failingPort, Dispatchers.Unconfined
        )
        assertTrue(failed is VaultBackupExportResult.Failed)
        assertEquals("IOException", (failed as VaultBackupExportResult.Failed).errorClassName)
        assertFalse(failed.toString().contains(secret))
        assertEquals(entryBefore, (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry)
        assertArrayEquals(fileBefore, file.readBytes())
        assertFalse(LocalBackupFailureLog.exportMessage(failed.errorClassName).contains(secret))

        // Unsupported firmware blocks export via the pure gate even if a cache exists.
        val snapshot = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.revisionUnsupported(),
            cache = VaultCacheReadResult.Loaded(entryBefore)
        )
        assertFalse(snapshot.exportGate.allowed)
        assertEquals(ExportGateReason.UNSUPPORTED_FIRMWARE, snapshot.exportGate.reason)
    }

    @Test
    fun legacySnapshotIsNeverAutoAssignedAndOnlyConfirmedMigrationRetiresIt() = runBlocking {
        val root = newRoot()
        writeLegacySnapshot(root)
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val legacyStore = PasswordBackupLocalStore(root)

        val initial = coordinator.loadSnapshot(addressA, Dispatchers.Unconfined)
        assertEquals(VaultCacheReadResult.Missing, initial.cache)
        assertTrue(initial.legacySnapshot is LegacySnapshotReadResult.Present)
        val preview = (initial.legacySnapshot as LegacySnapshotReadResult.Present).preview
        assertEquals(2, preview.recordCount)
        assertEquals("Legacy Device", preview.deviceName)
        assertEquals(fixedTime, preview.exportedAt)
        assertNull(preview.sourceRevision)
        // Detection only: legacy remains and no address cache is attached.
        assertTrue(legacyStore.read() is LocalBackupReadResult.Loaded)
        assertEquals(VaultCacheReadResult.Missing, cacheStore.read(addressA))
        assertEquals(VaultCacheReadResult.Missing, cacheStore.read(addressB))
        assertTrue(cacheStore.listAddresses().isEmpty())

        // Repeated loads before confirmation still do not assign or delete.
        val again = coordinator.loadSnapshot(addressA, Dispatchers.Unconfined)
        assertEquals(initial, again)
        assertTrue(legacyStore.read() is LocalBackupReadResult.Loaded)
        assertEquals(VaultCacheReadResult.Missing, cacheStore.read(addressA))

        // A failed migration write must leave legacy and cache untouched.
        val failingCoordinator = coordinator(root, FailingOps(failWrite = true, failReplace = false))
        val failedMigration = failingCoordinator.replaceCacheFromKeyboard(
            address = addressA,
            revision = 5UL,
            deviceName = "Keyboard",
            meta = buildValidMeta(),
            records = listOf(buildValidRecord("Alpha")),
            retireLegacySnapshot = true,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(failedMigration is VaultCacheOperationResult.Failed)
        assertTrue(legacyStore.read() is LocalBackupReadResult.Loaded)
        assertEquals(VaultCacheReadResult.Missing, cacheStore.read(addressA))

        // Confirmed migration: successful cache write at A=K then legacy retirement.
        val migrated = coordinator.replaceCacheFromKeyboard(
            address = addressA,
            revision = 5UL,
            deviceName = "Keyboard",
            meta = buildValidMeta(),
            records = listOf(buildValidRecord("Alpha")),
            retireLegacySnapshot = true,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(migrated is VaultCacheOperationResult.Saved)
        val entry = (migrated as VaultCacheOperationResult.Saved).entry
        assertEquals(5UL, entry.localRevision)
        assertFalse(entry.localChangePending)
        assertEquals(VaultCacheReadResult.Loaded(entry), cacheStore.read(addressA))
        assertEquals(VaultCacheReadResult.Missing, cacheStore.read(addressB))
        assertTrue(legacyStore.read() is LocalBackupReadResult.Missing)
        assertFalse(legacyStore.snapshotFile.exists())
        val after = coordinator.loadSnapshot(addressA, Dispatchers.Unconfined)
        assertEquals(VaultCacheReadResult.Loaded(entry), after.cache)
        assertEquals(LegacySnapshotReadResult.Missing, after.legacySnapshot)
        // Other/unset address still has no cache.
        assertEquals(VaultCacheReadResult.Missing, cacheStore.read(addressB))
        assertNotNull(VaultCacheAddress.normalize(addressA))
    }

    @Test
    fun exportPortRunsOnInjectedDispatcherThreadAndFailureStaysSecretFree() = runBlocking {
        val root = newRoot()
        val coordinator = coordinator(root)
        val meta = buildValidMeta()
        coordinator.replaceCacheFromKeyboard(
            addressA, 7UL, "Keyboard", meta, listOf(buildValidRecord("Alpha")), fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "vault-export-dispatcher")
        }
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val callerThread = Thread.currentThread().name
            val portThreads = mutableListOf<String>()
            val port = ExplicitBackupExportPort { payload, _ ->
                portThreads.add(Thread.currentThread().name)
                assertTrue(payload.contains("\"version\": 3,"))
            }
            val exported = coordinator.exportExplicit(
                address = addressA,
                fileName = "backup.json",
                exportedAt = fixedTime,
                port = port,
                dispatcher = dispatcher
            )
            assertTrue(exported is VaultBackupExportResult.Exported)
            assertEquals(1, portThreads.size)
            assertTrue(portThreads.single().startsWith("vault-export-dispatcher"))
            assertFalse(portThreads.single() == callerThread)

            val secret = "ExportDispatcherSecret_77"
            val failureThreads = mutableListOf<String>()
            val failingPort = ExplicitBackupExportPort { _, _ ->
                failureThreads.add(Thread.currentThread().name)
                throw IOException("failed $secret")
            }
            val failed = coordinator.exportExplicit(
                address = addressA,
                fileName = "backup.json",
                exportedAt = fixedTime,
                port = failingPort,
                dispatcher = dispatcher
            )
            assertTrue(failed is VaultBackupExportResult.Failed)
            assertEquals("IOException", (failed as VaultBackupExportResult.Failed).errorClassName)
            assertFalse(failed.toString().contains(secret))
            assertFalse(LocalBackupFailureLog.exportMessage(failed.errorClassName).contains(secret))
            assertEquals(1, failureThreads.size)
            assertTrue(failureThreads.single().startsWith("vault-export-dispatcher"))
            assertFalse(failureThreads.single() == callerThread)
        } finally {
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun importBackupRefusesEveryBlockedGateAndMutatesNothing() = runBlocking {
        val root = newRoot()
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val meta = buildValidMeta()
        coordinator.replaceCacheFromKeyboard(
            addressA, 10UL, "KB A", meta, listOf(buildValidRecord("Alpha")), fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        val entryBefore = (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry
        val file = cacheStore.entryFile(addressA)
        val bytesBefore = file.readBytes()
        val backup = parsedV3(99UL, device = "Blocked")
        val expected = ExpectedPreviousCache.Loaded(addressA, 10UL, false)

        val blockedReasons = ImportGateReason.values().filter { it != ImportGateReason.ALLOWED }
        assertTrue(blockedReasons.contains(ImportGateReason.CACHE_ADDRESS_MISMATCH))
        for (reason in blockedReasons) {
            val result = coordinator.importBackup(
                address = addressA,
                backup = backup,
                gate = ImportGateResult.blocked(reason),
                savedAt = "2026-12-26T13:14:16Z",
                expectedPrevious = expected,
                dispatcher = Dispatchers.Unconfined
            )
            assertTrue("reason=$reason must be rejected", result is VaultCacheOperationResult.Rejected)
            assertTrue(
                "reason should be named: $result",
                (result as VaultCacheOperationResult.Rejected).reason.contains(reason.name)
            )
            assertEquals(entryBefore, (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry)
            assertArrayEquals(bytesBefore, file.readBytes())
        }

        // Allowed gate with a stale expected address is also rejected.
        val mismatch = coordinator.importBackup(
            address = addressA,
            backup = backup,
            gate = ImportGateResult.allowed(),
            savedAt = "2026-12-26T13:14:16Z",
            expectedPrevious = ExpectedPreviousCache.Loaded(addressB, 10UL, false),
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(mismatch is VaultCacheOperationResult.Rejected)
        assertTrue((mismatch as VaultCacheOperationResult.Rejected).reason.contains("address"))
        assertEquals(entryBefore, (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry)
        assertArrayEquals(bytesBefore, file.readBytes())

        // Allowed path still advances A_old + 1 and sets pending.
        val applied = coordinator.importBackup(
            address = addressA,
            backup = backup,
            gate = ImportGateResult.allowed(),
            savedAt = "2026-12-26T13:14:16Z",
            expectedPrevious = expected,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(applied is VaultCacheOperationResult.Saved)
        val entryAfter = (applied as VaultCacheOperationResult.Saved).entry
        assertEquals(11UL, entryAfter.localRevision)
        assertTrue(entryAfter.localChangePending)
        assertEquals(entryAfter, (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry)
    }

    @Test
    fun explicitUseKeyboardVersionAllowsVerifiedRevisionDowngrade() = runBlocking {
        val root = newRoot()
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val localMeta = buildValidMeta()
        val localRecords = listOf(buildValidRecord("LocalNewer"))
        coordinator.replaceCacheFromKeyboard(
            addressA, 12UL, "Local Device", localMeta, localRecords, fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(
            coordinator.markLocalChangePending(addressA, Dispatchers.Unconfined) is
                VaultCacheOperationResult.Saved
        )
        val expected = ExpectedPreviousCache.Loaded(
            address = addressA,
            localRevision = 12UL,
            localChangePending = true
        )
        val localBytes = cacheStore.entryFile(addressA).readBytes()

        val keyboardMeta = buildValidMeta()
        val keyboardRecords = listOf(buildValidRecord("KeyboardOlder"))

        // Normal sync refuses to downgrade a newer local cache.
        val rejected = coordinator.replaceCacheFromKeyboard(
            address = addressA,
            revision = 5UL,
            deviceName = "Keyboard v5",
            meta = keyboardMeta,
            records = keyboardRecords,
            savedAt = fixedTime,
            expectedPrevious = expected,
            allowRevisionDowngrade = false,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(rejected is VaultCacheOperationResult.Rejected)
        assertArrayEquals(localBytes, cacheStore.entryFile(addressA).readBytes())
        val unchanged = (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry
        assertEquals(12UL, unchanged.localRevision)
        assertTrue(unchanged.localChangePending)
        assertEquals(localRecords, unchanged.records)

        // Explicit "Use keyboard version" may adopt the older keyboard revision
        // only with a matching previous-cache expectation.
        val applied = coordinator.replaceCacheFromKeyboard(
            address = addressA,
            revision = 5UL,
            deviceName = "Keyboard v5",
            meta = keyboardMeta,
            records = keyboardRecords,
            savedAt = fixedTime,
            expectedPrevious = expected,
            allowRevisionDowngrade = true,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(applied is VaultCacheOperationResult.Saved)
        val saved = (applied as VaultCacheOperationResult.Saved).entry
        assertEquals(addressA, saved.address)
        assertEquals(5UL, saved.localRevision)
        assertFalse(saved.localChangePending)
        assertEquals("Keyboard v5", saved.deviceName)
        assertArrayEquals(keyboardMeta.raw, saved.meta.raw)
        assertEquals(keyboardRecords, saved.records)
        assertEquals(VaultCacheReadResult.Loaded(saved), cacheStore.read(addressA))
    }

    @Test
    fun staleResolutionAndConcurrentActionsCannotOverwriteNewerCache() = runBlocking {
        val root = newRoot()
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val meta = buildValidMeta()
        val records = listOf(buildValidRecord("Alpha"))
        coordinator.replaceCacheFromKeyboard(
            addressA, 5UL, "KB A", meta, records, fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        val staleExpected = ExpectedPreviousCache.Loaded(addressA, 5UL, false)
        coordinator.replaceCacheFromKeyboard(
            addressA, 7UL, "KB A new", meta, records, fixedTime,
            expectedPrevious = staleExpected, dispatcher = Dispatchers.Unconfined
        )
        val newerBytes = cacheStore.entryFile(addressA).readBytes()

        // A stale resolution based on revision 5 cannot overwrite the newer 7.
        val staleAttempt = coordinator.replaceCacheFromKeyboard(
            addressA, 5UL, "Stale Keyboard", meta, records, fixedTime,
            expectedPrevious = staleExpected,
            allowRevisionDowngrade = true,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(staleAttempt is VaultCacheOperationResult.Rejected)
        assertArrayEquals(newerBytes, cacheStore.entryFile(addressA).readBytes())
        assertEquals(
            7UL,
            (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry.localRevision
        )

        // Even unchecked writes refuse a lower revision unless explicitly allowed.
        val downgrade = coordinator.replaceCacheFromKeyboard(
            addressA, 5UL, "Downgrade", meta, records, fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(downgrade is VaultCacheOperationResult.Rejected)
        assertArrayEquals(newerBytes, cacheStore.entryFile(addressA).readBytes())

        // Concurrent actions with the same expected previous: exactly one wins.
        val expected = ExpectedPreviousCache.Loaded(addressA, 7UL, false)
        val job8 = async(Dispatchers.Default) {
            coordinator.replaceCacheFromKeyboard(
                addressA, 8UL, "Writer8", meta, records, fixedTime,
                expectedPrevious = expected
            )
        }
        val job9 = async(Dispatchers.Default) {
            coordinator.replaceCacheFromKeyboard(
                addressA, 9UL, "Writer9", meta, records, fixedTime,
                expectedPrevious = expected
            )
        }
        val results = listOf(job8.await(), job9.await())
        assertEquals(1, results.count { it is VaultCacheOperationResult.Saved })
        assertEquals(1, results.count { it is VaultCacheOperationResult.Rejected })
        val finalEntry = (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry
        assertTrue(finalEntry.localRevision == 8UL || finalEntry.localRevision == 9UL)
        assertEquals(addressA, finalEntry.address)
    }

    @Test
    fun failedLegacyRetirementAfterCacheWriteKeepsCacheAndCanRetry() = runBlocking {
        for (throwOnDelete in listOf(false, true)) {
            val root = newRoot()
            writeLegacySnapshot(root)
            val realLegacyStore = PasswordBackupLocalStore(root)
            val failingStore = FailingDeleteLegacyStore(
                delegate = realLegacyStore,
                throwOnDelete = throwOnDelete,
                failDelete = true
            )
            val cacheStore = PasswordVaultCacheStore(root)
            val coordinator = PasswordVaultSyncCoordinator(
                cacheStore = cacheStore,
                legacyStore = failingStore,
                base64 = base64,
                clock = fixedClock
            )
            val meta = buildValidMeta()
            val records = listOf(buildValidRecord("Alpha"))
            val result = coordinator.replaceCacheFromKeyboard(
                address = addressA,
                revision = 5UL,
                deviceName = "Keyboard",
                meta = meta,
                records = records,
                savedAt = fixedTime,
                retireLegacySnapshot = true,
                expectedPrevious = ExpectedPreviousCache.Missing,
                dispatcher = Dispatchers.Unconfined
            )
            assertTrue("throw=$throwOnDelete result=$result", result is VaultCacheOperationResult.Saved)
            val saved = result as VaultCacheOperationResult.Saved
            assertTrue("throw=$throwOnDelete", saved.legacyRetirementPending)
            assertNotNull(saved.legacyRetirementErrorClassName)
            assertEquals(
                saved.entry,
                (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry
            )
            assertTrue(realLegacyStore.read() is LocalBackupReadResult.Loaded)
            assertTrue(realLegacyStore.snapshotFile.exists())

            failingStore.failDelete = false
            assertEquals(
                LegacyRetirementResult.Retired,
                coordinator.retireLegacySnapshot(Dispatchers.Unconfined)
            )
            assertTrue(realLegacyStore.read() is LocalBackupReadResult.Missing)
            assertFalse(realLegacyStore.snapshotFile.exists())
            assertEquals(
                saved.entry,
                (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry
            )
        }
    }

    @Test
    fun confirmMigrationCannotWriteAfterAnotherPathCreatedCache() = runBlocking {
        val root = newRoot()
        writeLegacySnapshot(root)
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val legacyStore = PasswordBackupLocalStore(root)
        val meta = buildValidMeta()
        val records = listOf(buildValidRecord("Alpha"))
        coordinator.replaceCacheFromKeyboard(
            addressA, 8UL, "Concurrent", meta, records, fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        val before = cacheStore.entryFile(addressA).readBytes()
        val migration = coordinator.replaceCacheFromKeyboard(
            address = addressA,
            revision = 5UL,
            deviceName = "Keyboard",
            meta = meta,
            records = records,
            savedAt = fixedTime,
            retireLegacySnapshot = true,
            expectedPrevious = ExpectedPreviousCache.Missing,
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(migration is VaultCacheOperationResult.Rejected)
        assertArrayEquals(before, cacheStore.entryFile(addressA).readBytes())
        assertEquals(
            8UL,
            (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry.localRevision
        )
        assertTrue(legacyStore.read() is LocalBackupReadResult.Loaded)
    }

    private class FailingDeleteLegacyStore(
        private val delegate: LocalBackupStore,
        private val throwOnDelete: Boolean,
        var failDelete: Boolean
    ) : LocalBackupStore {
        override fun write(backup: LocalVaultBackup) = delegate.write(backup)
        override fun read(): LocalBackupReadResult = delegate.read()
        override fun delete(): Boolean {
            if (failDelete) {
                if (throwOnDelete) throw IOException("injected legacy delete failure")
                return false
            }
            return delegate.delete()
        }
    }

    private class FailingOps(
        private val failWrite: Boolean,
        private val failReplace: Boolean
    ) : LocalBackupFileOps {
        override fun ensureDirectory(directory: File) {
            DefaultLocalBackupFileOps.ensureDirectory(directory)
        }

        override fun writeAndSync(file: File, bytes: ByteArray) {
            if (failWrite) {
                file.writeText("partial temp")
                throw IOException("injected write failure")
            }
            DefaultLocalBackupFileOps.writeAndSync(file, bytes)
        }

        override fun replace(temp: File, target: File) {
            if (failReplace) throw IOException("injected replace failure")
            DefaultLocalBackupFileOps.replace(temp, target)
        }
    }
}
