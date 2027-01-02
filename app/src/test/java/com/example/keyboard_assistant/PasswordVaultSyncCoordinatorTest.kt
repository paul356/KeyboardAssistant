// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.Dispatchers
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
            addressA, v3Rev5, "2026-12-26T13:14:16Z", Dispatchers.Unconfined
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
            addressB, v3Rev20, "2026-12-26T13:14:16Z", Dispatchers.Unconfined
        )
        assertEquals(
            11UL,
            (applied20 as VaultCacheOperationResult.Saved).entry.localRevision
        )
        assertFalse(applied20.entry.localRevision == 21UL)

        val legacyV2 = parsedV2()
        assertNull(legacyV2.sourceRevision)
        val legacyApplied = coordinator.importBackup(
            addressA, legacyV2, "2026-12-26T13:14:17Z", Dispatchers.Unconfined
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
            addressC, parsedV3(3UL), fixedTime, Dispatchers.Unconfined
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
            coordinator.importBackup(addressC, parsedConcurrent, fixedTime)
        }
        val job2 = async(Dispatchers.Default) {
            coordinator.importBackup(addressC, parsedConcurrent, fixedTime)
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
