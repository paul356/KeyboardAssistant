// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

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

class PasswordBackupLocalStoreTest {

    private val base64 = Base64TextEncoder { bytes ->
        Base64.getEncoder().encodeToString(bytes)
    }
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-26T13:14:15Z"), ZoneOffset.UTC)
    private val fixtureTime = "2026-12-26T13:14:15Z"
    private val roots = mutableListOf<File>()

    @After
    fun cleanup() {
        roots.forEach { it.deleteRecursively() }
    }

    private fun newRoot(): File {
        val root = File(Files.createTempDirectory("ka-local-backup-test").toFile(), "app-private")
        roots.add(root.parentFile)
        return root
    }

    private fun coordinator(
        root: File,
        ops: LocalBackupFileOps = DefaultLocalBackupFileOps,
        port: ExplicitBackupExportPort? = null
    ): PasswordVaultLocalBackupCoordinator {
        return PasswordVaultLocalBackupCoordinator(
            store = PasswordBackupLocalStore(root, fileOps = ops),
            base64 = base64,
            clock = fixedClock,
            explicitExportPort = port
        )
    }

    private fun recordsState(): PasswordsUiState.Records {
        val meta = buildValidMeta()
        val first = buildValidRecord(name = "Alpha")
        val second = buildValidRecord(name = "Mail")
        return PasswordsUiState.Records(
            meta = meta,
            records = listOf(first, second),
            corruptNames = listOf("CorruptOne", "CorruptTwo")
        )
    }

    @Test
    fun envelopeRoundTripPreservesV2PayloadAndMetadata() {
        val state = recordsState()
        val root = newRoot()
        val coordinator = coordinator(root)
        val backup = coordinator.buildLocalBackup(state, "KB \"A\"\n\\B", fixtureTime)
        assertNotNull(backup)
        backup!!

        assertEquals(LocalVaultBackup.SCHEMA_VERSION, backup.localSnapshotSchema)
        assertEquals(fixtureTime, backup.savedAt)
        assertEquals(2, backup.recordCount)
        assertEquals("KB \"A\"\n\\B", backup.deviceName)
        assertEquals(PasswordBackupJson.VERSION, backup.payloadSchemaVersion)

        val exported = PasswordBackupExport.buildPayload(
            state = state,
            deviceName = "KB \"A\"\n\\B",
            exportedAt = fixtureTime,
            base64 = base64
        )
        assertEquals(exported, backup.payload)
        assertTrue(backup.payload!!.contains("\"format\": \"esp32_keyboard_password_backup\""))
        assertTrue(backup.payload.contains("\"version\": 2,"))
        assertTrue(backup.payload.contains("\"name\": \"Alpha\""))
        assertTrue(backup.payload.contains("\"name\": \"Mail\""))
        assertFalse(backup.payload.contains("CorruptOne"))
        assertFalse(backup.payload.contains("CorruptTwo"))

        val envelope = LocalBackupEnvelopeJson.encode(backup)
        val keys = Regex("\"([a-z_]+)\":").findAll(envelope).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf(
                "local_snapshot_schema",
                "saved_at",
                "record_count",
                "device",
                "payload_schema_version",
                "payload"
            ),
            keys
        )
        val decoded = LocalBackupEnvelopeJson.decode(envelope)
        assertEquals(backup, decoded)
        assertEquals(backup.payload, decoded.payload)
    }

    @Test
    fun emptyMetaOnlyVaultSnapshotIsValid() {
        val meta = buildValidMeta()
        val root = newRoot()
        val coordinator = coordinator(root)
        val result = coordinator.saveAfterRefresh(
            VaultReadResult.Empty(meta),
            deviceName = "Keyboard",
            savedAt = fixtureTime
        )
        assertTrue(result is LocalBackupResult.Saved)
        val saved = (result as LocalBackupResult.Saved).backup
        assertEquals(0, saved.recordCount)
        assertEquals(PasswordBackupJson.VERSION, saved.payloadSchemaVersion)
        assertTrue(saved.payload.contains("\"records\": []"))
        val loaded = PasswordBackupLocalStore(root).read()
        assertTrue(loaded is LocalBackupReadResult.Loaded)
        assertEquals(saved, (loaded as LocalBackupReadResult.Loaded).backup)
        assertEquals(
            LocalBackupStatus.Saved(fixtureTime, 0, "Keyboard"),
            coordinator.loadStatus()
        )
    }

    @Test
    fun storeWritesAtomicallyInsideInjectedRootAndOverwrites() {
        val root = newRoot()
        val store = PasswordBackupLocalStore(root)
        val coordinator = PasswordVaultLocalBackupCoordinator(store, base64, fixedClock)

        val first = coordinator.buildLocalBackup(
            PasswordsUiState.Empty(buildValidMeta()),
            "DeviceOne",
            "2026-12-26T13:14:15Z"
        )!!
        store.write(first)
        val snapshotFile = store.snapshotFile
        assertEquals(File(root, PasswordBackupLocalStore.DEFAULT_FILE_NAME), snapshotFile)
        assertEquals(snapshotFile.parentFile, root)
        assertEquals(listOf(PasswordBackupLocalStore.DEFAULT_FILE_NAME), root.list()!!.toList())
        assertEquals(
            LocalBackupReadResult.Loaded(first),
            store.read()
        )

        val second = coordinator.buildLocalBackup(
            recordsState(),
            "DeviceTwo",
            "2026-12-26T13:14:16Z"
        )!!
        store.write(second)
        assertEquals(listOf(PasswordBackupLocalStore.DEFAULT_FILE_NAME), root.list()!!.toList())
        assertEquals(LocalBackupReadResult.Loaded(second), store.read())

        // Fresh store instance (app restart) reads the latest snapshot.
        val restarted = PasswordBackupLocalStore(root).read()
        assertEquals(LocalBackupReadResult.Loaded(second), restarted)
        assertEquals(
            LocalBackupStatus.Saved("2026-12-26T13:14:16Z", 2, "DeviceTwo"),
            PasswordVaultLocalBackupCoordinator(PasswordBackupLocalStore(root), base64, fixedClock).loadStatus()
        )
    }

    @Test
    fun envelopeEscapesUnicodeQuotesAndControlCharacters() {
        val backup = LocalVaultBackup(
            localSnapshotSchema = LocalVaultBackup.SCHEMA_VERSION,
            savedAt = fixtureTime,
            recordCount = 0,
            deviceName = "键盘 \"A\"\n\t\\",
            payloadSchemaVersion = PasswordBackupJson.VERSION,
            payload = PasswordBackupExport.buildPayload(
                PasswordsUiState.Empty(buildValidMeta()),
                "键盘 \"A\"\n\t\\",
                fixtureTime,
                base64
            )!!
        )
        val encoded = LocalBackupEnvelopeJson.encode(backup)
        assertEquals(backup, LocalBackupEnvelopeJson.decode(encoded))
    }

    @Test
    fun noPlaintextPasswordsOrLocalPasswordInEnvelopeOrMetadata() {
        val localPassword = "LocalPass9876!"
        val plaintextSecret = "PlainSecret_X9"
        val state = recordsState()
        val coordinator = PasswordVaultLocalBackupCoordinator(
            store = PasswordBackupLocalStore(newRoot()),
            base64 = base64,
            clock = fixedClock
        )
        val backup = coordinator.buildLocalBackup(state, "Keyboard", fixtureTime)!!
        val envelope = LocalBackupEnvelopeJson.encode(backup)
        assertFalse(envelope.contains(localPassword))
        assertFalse(envelope.contains(plaintextSecret))
        assertFalse(envelope.contains("\"password\""))
        assertFalse(envelope.contains("\"local_password\""))
        assertFalse(envelope.contains("\"secret\""))
        assertFalse(backup.payload.contains(localPassword))
        assertFalse(backup.payload.contains(plaintextSecret))
        assertFalse(backup.payload.contains("\"password\""))
        assertFalse(backup.payload.contains("\"local_password\""))
        assertEquals(PasswordBackupLocalStore.DEFAULT_FILE_NAME, "vault-local-backup.json")
        assertFalse(PasswordBackupLocalStore.DEFAULT_FILE_NAME.contains(localPassword))
        assertFalse(PasswordBackupLocalStore.DEFAULT_FILE_NAME.contains(plaintextSecret))
    }

    @Test
    fun missingCorruptAndTamperedSnapshotsAreHandledGracefully() {
        val root = newRoot()
        val store = PasswordBackupLocalStore(root)
        assertEquals(LocalBackupReadResult.Missing, store.read())
        val coordinator = PasswordVaultLocalBackupCoordinator(store, base64, fixedClock)
        assertEquals(LocalBackupStatus.None, coordinator.loadStatus())

        root.mkdirs()
        store.snapshotFile.writeText("not json at all")
        assertTrue(store.read() is LocalBackupReadResult.Corrupt)
        val status = coordinator.loadStatus()
        assertTrue(status is LocalBackupStatus.Failed)
        assertNull((status as LocalBackupStatus.Failed).lastSaved)
        assertTrue(status.message.isNotBlank())

        val valid = coordinator.buildLocalBackup(recordsState(), "Keyboard", fixtureTime)!!
        val envelope = LocalBackupEnvelopeJson.encode(valid)
        store.snapshotFile.writeText(envelope)
        assertEquals(LocalBackupReadResult.Loaded(valid), store.read())

        val tamperedSchema = envelope.replace(
            "\"local_snapshot_schema\": 1",
            "\"local_snapshot_schema\": 2"
        )
        assertTrue(decodeThrows(tamperedSchema))
        val tamperedCount = envelope.replace("\"record_count\": 2", "\"record_count\": 1")
        assertTrue(decodeThrows(tamperedCount))
        val tamperedPayloadVersion = envelope.replace(
            "\"payload_schema_version\": 2",
            "\"payload_schema_version\": 1"
        )
        assertTrue(decodeThrows(tamperedPayloadVersion))
        val tamperedSavedAt = envelope.replace(
            "\"saved_at\": \"$fixtureTime\"",
            "\"saved_at\": \"2026-12-26T13:14:16Z\""
        )
        assertTrue(decodeThrows(tamperedSavedAt))
        val tamperedDevice = LocalVaultBackup(
            localSnapshotSchema = LocalVaultBackup.SCHEMA_VERSION,
            savedAt = fixtureTime,
            recordCount = valid.recordCount,
            deviceName = "OtherDevice",
            payloadSchemaVersion = PasswordBackupJson.VERSION,
            payload = valid.payload
        )
        assertTrue(decodeThrows(LocalBackupEnvelopeJson.encode(tamperedDevice)))
        assertTrue(decodeThrows("{\"local_snapshot_schema\": 1, \"payload\": \"{"))
        assertTrue(decodeThrows("[]"))

        // A corrupt snapshot file does not crash read/status and stays in place.
        store.snapshotFile.writeText(tamperedCount)
        assertTrue(store.read() is LocalBackupReadResult.Corrupt)
        assertEquals(tamperedCount, store.snapshotFile.readText())

        // A directory at the snapshot path is also reported as corrupt.
        store.snapshotFile.delete()
        store.snapshotFile.mkdirs()
        assertTrue(store.read() is LocalBackupReadResult.Corrupt)
    }

    private fun decodeThrows(json: String): Boolean {
        return try {
            LocalBackupEnvelopeJson.decode(json)
            false
        } catch (e: LocalBackupFormatException) {
            true
        }
    }

    @Test
    fun writeFailurePreservesPreviousSnapshotByteIdenticalAndCleansTemp() {
        val root = newRoot()
        val normalStore = PasswordBackupLocalStore(root)
        val coordinator = PasswordVaultLocalBackupCoordinator(normalStore, base64, fixedClock)
        val previous = coordinator.buildLocalBackup(
            PasswordsUiState.Empty(buildValidMeta()),
            "DeviceOne",
            "2026-12-26T13:14:15Z"
        )!!
        normalStore.write(previous)
        val previousBytes = normalStore.snapshotFile.readBytes()

        for (failingOps in listOf(
            FailingOps(failWrite = true, failReplace = false),
            FailingOps(failWrite = false, failReplace = true)
        )) {
            val failingStore = PasswordBackupLocalStore(root, fileOps = failingOps)
            val failingCoordinator = PasswordVaultLocalBackupCoordinator(
                failingStore,
                base64,
                fixedClock
            )
            val result = failingCoordinator.saveNow(
                recordsState(),
                "DeviceTwo",
                "2026-12-26T13:14:16Z"
            )
            assertTrue("ops=$failingOps result=$result", result is LocalBackupResult.Failed)
            val failed = result as LocalBackupResult.Failed
            assertEquals("IOException", failed.errorClassName)
            assertEquals(previous, failed.previous)
            assertArrayEquals(previousBytes, normalStore.snapshotFile.readBytes())
            assertEquals(LocalBackupReadResult.Loaded(previous), normalStore.read())
            assertEquals(
                listOf(PasswordBackupLocalStore.DEFAULT_FILE_NAME),
                root.list()!!.toList()
            )
            assertEquals(
                LocalBackupStatus.Failed(
                    "Local backup failed; previous backup kept",
                    LocalBackupStatus.Saved("2026-12-26T13:14:15Z", 0, "DeviceOne")
                ),
                LocalBackupStatusReducer.apply(
                    previous.toSavedStatus(),
                    failed
                )
            )
        }
    }

    @Test
    fun firstWriteFailureLeavesNoSnapshotAndNoTempFiles() {
        val root = newRoot()
        val failingStore = PasswordBackupLocalStore(
            root,
            fileOps = FailingOps(failWrite = true, failReplace = false)
        )
        val coordinator = PasswordVaultLocalBackupCoordinator(failingStore, base64, fixedClock)
        val result = coordinator.saveNow(
            PasswordsUiState.Empty(buildValidMeta()),
            "DeviceOne",
            fixtureTime
        )
        assertTrue(result is LocalBackupResult.Failed)
        val failed = result as LocalBackupResult.Failed
        assertNull(failed.previous)
        assertEquals(LocalBackupReadResult.Missing, failingStore.read())
        assertTrue(root.exists())
        assertTrue(root.list()!!.isEmpty())
        assertEquals(
            LocalBackupStatus.Failed("Local backup failed", null),
            LocalBackupStatusReducer.apply(LocalBackupStatus.None, failed)
        )
    }

    @Test
    fun configuredFileNameMustStayInRoot() {
        val root = newRoot()
        val store = PasswordBackupLocalStore(root)
        assertEquals(
            File(root, "vault-local-backup.json").canonicalFile,
            store.snapshotFile.canonicalFile
        )
        assertTrue(store.snapshotFile.canonicalPath.startsWith(root.canonicalPath + File.separator))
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
                // Simulate a partially written temp file before failing.
                file.writeText("partial secret-free temp")
                throw IOException("injected write failure")
            }
            DefaultLocalBackupFileOps.writeAndSync(file, bytes)
        }

        override fun replace(temp: File, target: File) {
            if (failReplace) {
                throw IOException("injected replace failure")
            }
            DefaultLocalBackupFileOps.replace(temp, target)
        }
    }
}
