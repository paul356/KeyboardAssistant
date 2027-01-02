// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Locale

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
        ops: LocalBackupFileOps = DefaultLocalBackupFileOps
    ): PasswordVaultLocalBackupCoordinator {
        return PasswordVaultLocalBackupCoordinator(
            store = PasswordBackupLocalStore(root, fileOps = ops),
            base64 = base64,
            clock = fixedClock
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

    private fun recordsResult(): VaultReadResult.Records {
        val state = recordsState()
        return VaultReadResult.Records(
            meta = state.meta,
            records = state.records,
            corruptNames = state.corruptNames
        )
    }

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

    private fun loadStatus(coordinator: PasswordVaultLocalBackupCoordinator): LocalBackupStatus? {
        return runBlocking {
            coordinator.loadStatusForToken(
                token = coordinator.currentToken(),
                dispatcher = Dispatchers.Unconfined
            )
        }
    }

    @Test
    fun envelopeRoundTripPreservesV2PayloadAndMetadata() {
        val root = newRoot()
        val coordinator = coordinator(root)
        val backup = coordinator.prepareRefreshBackup(
            recordsResult(),
            "KB \"A\"\n\\B",
            fixtureTime
        )
        assertNotNull(backup)
        backup!!

        assertEquals(LocalVaultBackup.SCHEMA_VERSION, backup.localSnapshotSchema)
        assertEquals(fixtureTime, backup.savedAt)
        assertEquals(2, backup.recordCount)
        assertEquals("KB \"A\"\n\\B", backup.deviceName)
        assertEquals(PasswordBackupJson.VERSION, backup.payloadSchemaVersion)

        val exported = PasswordBackupExport.buildPayload(
            state = recordsState(),
            deviceName = "KB \"A\"\n\\B",
            exportedAt = fixtureTime,
            base64 = base64
        )
        assertEquals(exported, backup.payload)
        assertTrue(backup.payload.contains("\"format\": \"esp32_keyboard_password_backup\""))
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
        val result = saveRefresh(
            coordinator,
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
            loadStatus(coordinator)
        )
    }

    @Test
    fun storeWritesAtomicallyInsideBackupDirectoryAndOverwrites() {
        val root = newRoot()
        val store = PasswordBackupLocalStore(root)
        val coordinator = PasswordVaultLocalBackupCoordinator(store, base64, fixedClock)

        val first = coordinator.prepareRefreshBackup(
            VaultReadResult.Empty(buildValidMeta()),
            "DeviceOne",
            "2026-12-26T13:14:15Z"
        )!!
        store.write(first)
        val backupDir = File(root, PasswordBackupLocalStore.BACKUP_DIR_NAME)
        val snapshotFile = store.snapshotFile
        assertEquals(backupDir, store.backupDirectory)
        assertEquals(File(backupDir, PasswordBackupLocalStore.DEFAULT_FILE_NAME), snapshotFile)
        assertEquals(snapshotFile.parentFile, backupDir)
        assertEquals(listOf(PasswordBackupLocalStore.BACKUP_DIR_NAME), root.list()!!.toList())
        assertEquals(
            listOf(PasswordBackupLocalStore.DEFAULT_FILE_NAME),
            backupDir.list()!!.toList()
        )
        assertEquals(LocalBackupReadResult.Loaded(first), store.read())

        val second = coordinator.prepareRefreshBackup(
            recordsResult(),
            "DeviceTwo",
            "2026-12-26T13:14:16Z"
        )!!
        store.write(second)
        assertEquals(
            listOf(PasswordBackupLocalStore.DEFAULT_FILE_NAME),
            backupDir.list()!!.toList()
        )
        assertEquals(LocalBackupReadResult.Loaded(second), store.read())

        // Fresh store instance (app restart) reads the latest snapshot.
        val restarted = PasswordBackupLocalStore(root).read()
        assertEquals(LocalBackupReadResult.Loaded(second), restarted)
        assertEquals(
            LocalBackupStatus.Saved("2026-12-26T13:14:16Z", 2, "DeviceTwo"),
            loadStatus(
                PasswordVaultLocalBackupCoordinator(
                    PasswordBackupLocalStore(root),
                    base64,
                    fixedClock
                )
            )
        )
    }

    @Test
    fun envelopeEscapesUnicodeQuotesAndControlCharacters() {
        val device = "键盘 \"A\"\n\t\\"
        val backup = LocalVaultBackup(
            localSnapshotSchema = LocalVaultBackup.SCHEMA_VERSION,
            savedAt = fixtureTime,
            recordCount = 0,
            deviceName = device,
            payloadSchemaVersion = PasswordBackupJson.VERSION,
            payload = PasswordBackupExport.buildPayload(
                PasswordsUiState.Empty(buildValidMeta()),
                device,
                fixtureTime,
                base64
            )!!
        )
        val encoded = LocalBackupEnvelopeJson.encode(backup)
        assertEquals(backup, LocalBackupEnvelopeJson.decode(encoded))
    }

    @Test
    fun snapshotSchemaStrictlyContainsOnlyAllowedFieldsAndNoSecretLeaks() {
        val plaintextSecret = "PlainSecret_X9"
        val recordNameSentinel = "LeakProbe"
        val deviceName = "Keyboard"
        val state = PasswordsUiState.Records(
            meta = buildValidMeta(),
            records = listOf(
                VaultRecord(
                    name = recordNameSentinel,
                    nonce = ByteArray(12) { 1 },
                    ciphertext = plaintextSecret.toByteArray(Charsets.UTF_8),
                    tag = ByteArray(16) { 2 },
                    rawRecord = ByteArray(0)
                ),
                buildValidRecord(name = "Mail")
            ),
            corruptNames = listOf("CorruptOne")
        )
        val root = newRoot()
        val coordinator = coordinator(root)
        val backup = coordinator.prepareRefreshBackup(
            VaultReadResult.Records(state.meta, state.records, state.corruptNames),
            deviceName,
            fixtureTime
        )!!
        val envelopeText = LocalBackupEnvelopeJson.encode(backup)
        val store = PasswordBackupLocalStore(root)
        store.write(backup)
        val storedText = store.snapshotFile.readText(Charsets.UTF_8)
        assertEquals(envelopeText, storedText)

        val env = parseObject(storedText)
        assertEquals(
            listOf(
                "local_snapshot_schema",
                "saved_at",
                "record_count",
                "device",
                "payload_schema_version",
                "payload"
            ),
            env.fields.keys.toList()
        )
        assertEquals(LocalVaultBackup.SCHEMA_VERSION.toLong(), env.longField("local_snapshot_schema"))
        assertEquals(fixtureTime, env.stringField("saved_at"))
        assertEquals(2L, env.longField("record_count"))
        assertEquals(deviceName, env.stringField("device"))
        assertEquals(PasswordBackupJson.VERSION.toLong(), env.longField("payload_schema_version"))
        assertNoForbiddenKeys(env)

        val payloadObj = parseObject(env.stringField("payload"))
        assertEquals(
            listOf("format", "version", "exported_at", "device", "vault_meta", "records"),
            payloadObj.fields.keys.toList()
        )
        assertEquals(PasswordBackupJson.FORMAT, payloadObj.stringField("format"))
        assertEquals(PasswordBackupJson.VERSION.toLong(), payloadObj.longField("version"))
        assertEquals(fixtureTime, payloadObj.stringField("exported_at"))
        assertEquals(deviceName, payloadObj.stringField("device"))
        assertTrue(payloadObj.stringField("vault_meta").isNotEmpty())
        val records = (payloadObj.fields["records"] as BackupJsonValue.JsonArray).items
        assertEquals(2, records.size)
        for (record in records) {
            val recordObj = record as BackupJsonValue.JsonObject
            assertEquals(
                listOf("name", "nonce", "ciphertext", "tag", "raw_record"),
                recordObj.fields.keys.toList()
            )
        }
        val firstRecord = records[0] as BackupJsonValue.JsonObject
        val secondRecord = records[1] as BackupJsonValue.JsonObject
        assertEquals(recordNameSentinel, firstRecord.stringField("name"))
        assertEquals("Mail", secondRecord.stringField("name"))
        assertEquals(
            Base64.getEncoder().encodeToString(plaintextSecret.toByteArray(Charsets.UTF_8)),
            firstRecord.stringField("ciphertext")
        )

        // Record-name sentinel is allowed only in payload record names.
        val nonPayloadLeaves = env.fields
            .filterKeys { it != "payload" }
            .values
            .flatMap { jsonLeaves(it) }
        assertTrue(nonPayloadLeaves.none { it.contains(recordNameSentinel) })
        val payloadNonRecordLeaves = payloadObj.fields
            .filterKeys { it != "records" }
            .values
            .flatMap { jsonLeaves(it) }
        assertTrue(payloadNonRecordLeaves.none { it.contains(recordNameSentinel) })
        for (record in records) {
            val recordObj = record as BackupJsonValue.JsonObject
            val nonNameLeaves = recordObj.fields
                .filterKeys { it != "name" }
                .values
                .flatMap { jsonLeaves(it) }
            assertTrue(nonNameLeaves.none { it.contains(recordNameSentinel) })
        }
        assertTrue(jsonLeaves(env).none { it.contains(plaintextSecret) })

        // Status/formatter/error strings never carry payload/secret data.
        val loadedStatus = loadStatus(coordinator)
        assertTrue(loadedStatus is LocalBackupStatus.Saved)
        val saved = loadedStatus as LocalBackupStatus.Saved
        val statusText = LocalBackupStatusFormatter.format(saved)
        for (text in listOf(
            saved.toString(),
            statusText.toString(),
            LocalBackupStatus.Failed(
                "Local backup failed",
                LocalBackupStatus.Saved(fixtureTime, 2, "Keyboard")
            ).toString()
        )) {
            assertFalse(text.contains(recordNameSentinel))
            assertFalse(text.contains(plaintextSecret))
            assertFalse(text.contains("\"payload\""))
        }
    }

    private fun parseObject(text: String): BackupJsonValue.JsonObject {
        return BackupJsonParser(text).parse() as BackupJsonValue.JsonObject
    }

    private fun BackupJsonValue.JsonObject.stringField(key: String): String {
        return (fields[key] as BackupJsonValue.JsonString).value
    }

    private fun BackupJsonValue.JsonObject.longField(key: String): Long {
        return (fields[key] as BackupJsonValue.JsonNumber).raw.toLong()
    }

    private fun jsonLeaves(value: BackupJsonValue): List<String> {
        return when (value) {
            is BackupJsonValue.JsonString -> listOf(value.value)
            is BackupJsonValue.JsonNumber -> listOf(value.raw)
            is BackupJsonValue.JsonBoolean -> listOf(value.value.toString())
            is BackupJsonValue.JsonObject -> value.fields.values.flatMap { jsonLeaves(it) }
            is BackupJsonValue.JsonArray -> value.items.flatMap { jsonLeaves(it) }
            BackupJsonValue.JsonNull -> emptyList()
        }
    }

    private fun assertNoForbiddenKeys(value: BackupJsonValue) {
        when (value) {
            is BackupJsonValue.JsonObject -> {
                for ((key, field) in value.fields) {
                    val lower = key.lowercase(Locale.ROOT)
                    assertFalse(
                        "forbidden key: $key",
                        lower.contains("password") ||
                            lower.contains("secret") ||
                            lower.contains("plaintext") ||
                            lower == "kek" ||
                            lower == "decrypt" ||
                            lower == "id"
                    )
                    assertNoForbiddenKeys(field)
                }
            }
            is BackupJsonValue.JsonArray -> value.items.forEach { assertNoForbiddenKeys(it) }
            else -> Unit
        }
    }

    @Test
    fun missingCorruptAndTamperedSnapshotsAreHandledGracefully() {
        val root = newRoot()
        val store = PasswordBackupLocalStore(root)
        assertEquals(LocalBackupReadResult.Missing, store.read())
        val coordinator = coordinator(root)
        assertEquals(LocalBackupStatus.None, loadStatus(coordinator))

        store.backupDirectory.mkdirs()
        store.snapshotFile.writeText("not json at all")
        assertTrue(store.read() is LocalBackupReadResult.Corrupt)
        val status = loadStatus(coordinator)
        assertTrue(status is LocalBackupStatus.Failed)
        assertNull((status as LocalBackupStatus.Failed).lastSaved)
        assertTrue(status.message.isNotBlank())

        val valid = coordinator.prepareRefreshBackup(recordsResult(), "Keyboard", fixtureTime)!!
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
        val errorSentinel = "ErrorSecret_42"
        val normalStore = PasswordBackupLocalStore(root)
        val coordinator = PasswordVaultLocalBackupCoordinator(normalStore, base64, fixedClock)
        val previous = coordinator.prepareRefreshBackup(
            VaultReadResult.Empty(buildValidMeta()),
            "DeviceOne",
            "2026-12-26T13:14:15Z"
        )!!
        normalStore.write(previous)
        val previousBytes = normalStore.snapshotFile.readBytes()
        val backupDir = File(root, PasswordBackupLocalStore.BACKUP_DIR_NAME)

        for (failingOps in listOf(
            FailingOps(
                failWrite = true,
                failReplace = false,
                errorMessage = "injected write failure secret:$errorSentinel"
            ),
            FailingOps(
                failWrite = false,
                failReplace = true,
                errorMessage = "injected replace failure secret:$errorSentinel"
            )
        )) {
            val failingStore = PasswordBackupLocalStore(root, fileOps = failingOps)
            val failingCoordinator = PasswordVaultLocalBackupCoordinator(
                failingStore,
                base64,
                fixedClock
            )
            val result = saveRefresh(
                failingCoordinator,
                recordsResult(),
                "DeviceTwo",
                "2026-12-26T13:14:16Z"
            )
            assertTrue("ops=$failingOps result=$result", result is LocalBackupResult.Failed)
            val failed = result as LocalBackupResult.Failed
            assertEquals("IOException", failed.errorClassName)
            assertEquals(previous, failed.previous)
            assertFalse(failed.toString().contains(errorSentinel))
            assertArrayEquals(previousBytes, normalStore.snapshotFile.readBytes())
            assertEquals(LocalBackupReadResult.Loaded(previous), normalStore.read())
            assertEquals(listOf(PasswordBackupLocalStore.BACKUP_DIR_NAME), root.list()!!.toList())
            assertEquals(
                listOf(PasswordBackupLocalStore.DEFAULT_FILE_NAME),
                backupDir.list()!!.toList()
            )
            val failedStatus = LocalBackupStatusReducer.apply(
                previous.toSavedStatus(),
                failed
            )
            assertEquals(
                LocalBackupStatus.Failed(
                    "Local backup failed; previous backup kept",
                    LocalBackupStatus.Saved("2026-12-26T13:14:15Z", 0, "DeviceOne")
                ),
                failedStatus
            )
            assertFalse(failedStatus.toString().contains(errorSentinel))
            assertFalse(
                LocalBackupStatusFormatter.format(failedStatus).toString().contains(errorSentinel)
            )
            val logMessage = LocalBackupFailureLog.message(failed)
            assertTrue(logMessage.contains("IOException"))
            assertFalse(logMessage.contains(errorSentinel))
            assertFalse(logMessage.contains("payload"))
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
        val result = saveRefresh(
            coordinator,
            VaultReadResult.Empty(buildValidMeta()),
            "DeviceOne",
            fixtureTime
        )
        assertTrue(result is LocalBackupResult.Failed)
        val failed = result as LocalBackupResult.Failed
        assertNull(failed.previous)
        assertEquals(LocalBackupReadResult.Missing, failingStore.read())
        assertTrue(root.exists())
        assertEquals(listOf(PasswordBackupLocalStore.BACKUP_DIR_NAME), root.list()!!.toList())
        assertTrue(failingStore.backupDirectory.list()!!.isEmpty())
        assertEquals(
            LocalBackupStatus.Failed("Local backup failed", null),
            LocalBackupStatusReducer.apply(LocalBackupStatus.None, failed)
        )
    }

    @Test
    fun configuredFileNameStaysInExcludedBackupDirectoryAndRejectsEscape() {
        val root = newRoot()
        val store = PasswordBackupLocalStore(root)
        val expectedDir = File(root, PasswordBackupLocalStore.BACKUP_DIR_NAME).canonicalFile
        val expectedFile = File(expectedDir, PasswordBackupLocalStore.DEFAULT_FILE_NAME).canonicalFile
        assertEquals(expectedDir, store.backupDirectory.canonicalFile)
        assertEquals(expectedFile, store.snapshotFile.canonicalFile)
        assertTrue(store.snapshotFile.canonicalPath.startsWith(expectedDir.path + File.separator))
        try {
            PasswordBackupLocalStore(root, fileName = "../escape.json")
            fail("Expected invalid fileName to be rejected")
        } catch (e: IllegalArgumentException) {
            // Expected.
        }
    }

    private class FailingOps(
        private val failWrite: Boolean,
        private val failReplace: Boolean,
        private val errorMessage: String = "injected failure"
    ) : LocalBackupFileOps {
        override fun ensureDirectory(directory: File) {
            DefaultLocalBackupFileOps.ensureDirectory(directory)
        }

        override fun writeAndSync(file: File, bytes: ByteArray) {
            if (failWrite) {
                // Simulate a partially written temp file before failing.
                file.writeText("partial secret-free temp")
                throw IOException(errorMessage)
            }
            DefaultLocalBackupFileOps.writeAndSync(file, bytes)
        }

        override fun replace(temp: File, target: File) {
            if (failReplace) {
                throw IOException(errorMessage)
            }
            DefaultLocalBackupFileOps.replace(temp, target)
        }
    }
}
