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
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Base64

class PasswordVaultCacheTest {

    private val base64 = Base64TextEncoder { bytes ->
        Base64.getEncoder().encodeToString(bytes)
    }
    private val roots = mutableListOf<File>()
    private val addressA = "AA:BB:CC:DD:EE:FF"
    private val addressB = "11:22:33:44:55:66"

    @After
    fun cleanup() {
        roots.forEach { it.deleteRecursively() }
    }

    private fun newRoot(): File {
        val root = File(Files.createTempDirectory("ka-vault-cache-test").toFile(), "app-private")
        roots.add(root.parentFile)
        return root
    }

    private fun entry(
        address: String = addressA,
        revision: ULong = 5UL,
        pending: Boolean = false,
        device: String = "Keyboard",
        savedAt: String = "2026-12-26T13:14:15Z",
        meta: VaultMeta = buildValidMeta(),
        records: List<VaultRecord> = listOf(buildValidRecord("Alpha"))
    ): VaultCacheEntry {
        return createCacheEntryFromKeyboard(
            address = address,
            revision = revision,
            deviceName = device,
            savedAt = savedAt,
            meta = meta,
            records = records
        ).copy(localChangePending = pending)
    }

    private fun parsedBackup(
        revision: ULong,
        legacyV2: Boolean = false,
        device: String = "BackupDevice",
        recordName: String = "Imported"
    ): ParsedPasswordBackup {
        val meta = buildValidMeta()
        val record = buildValidRecord(recordName)
        val json = if (legacyV2) {
            PasswordBackupJson.buildLegacyV2(
                meta, listOf(record), device, "2026-12-26T13:14:15Z", base64
            )
        } else {
            PasswordBackupJson.build(
                meta, listOf(record), device, "2026-12-26T13:14:15Z", revision, base64
            )
        }
        return PasswordBackupParser.parse(json)
    }

    @Test
    fun addressNormalizationAndFileNameSafety() {
        assertEquals(addressA, VaultCacheAddress.normalize("  aa:bb:cc:dd:ee:ff "))
        assertNull(VaultCacheAddress.normalize(null))
        assertNull(VaultCacheAddress.normalize(""))
        assertNull(VaultCacheAddress.normalize("not-a-mac"))
        assertNull(VaultCacheAddress.normalize("AA:BB:CC:DD:EE"))
        assertNull(VaultCacheAddress.normalize("GG:BB:CC:DD:EE:FF"))
        assertNull(VaultCacheAddress.normalize("../AA:BB:CC:DD:EE:FF"))
        assertEquals("AA-BB-CC-DD-EE-FF.json", VaultCacheAddress.fileName(addressA))
        try {
            VaultCacheAddress.fileName("../escape")
            fail("Expected invalid address rejection")
        } catch (e: IllegalArgumentException) {
            // Expected.
        }
        try {
            createCacheEntryFromKeyboard(
                "bad", 1UL, "Keyboard", "now", buildValidMeta(), emptyList()
            )
            fail("Expected invalid address")
        } catch (e: IllegalArgumentException) {
            // Expected.
        }
    }

    @Test
    fun perAddressIsolationRestartAndCrossAddressMixRejection() {
        val root = newRoot()
        val store = PasswordVaultCacheStore(root)
        assertEquals(VaultCacheReadResult.Missing, store.read(addressA))
        assertEquals(emptyList<String>(), store.listAddresses())

        val a = entry(address = addressA, revision = 5UL, pending = false, device = "KB A")
        val b = entry(address = addressB, revision = 9UL, pending = true, device = "KB B")
        store.write(a)
        store.write(b)

        assertEquals(VaultCacheReadResult.Loaded(a), store.read(addressA))
        assertEquals(VaultCacheReadResult.Loaded(b), store.read(addressB))
        // Lowercase reads the normalized address entry.
        assertEquals(VaultCacheReadResult.Loaded(a), store.read("aa:bb:cc:dd:ee:ff"))
        assertEquals(listOf(addressB, addressA).sorted(), store.listAddresses())

        val restarted = PasswordVaultCacheStore(root)
        assertEquals(VaultCacheReadResult.Loaded(a), restarted.read(addressA))
        assertEquals(VaultCacheReadResult.Loaded(b), restarted.read(addressB))
        assertEquals(
            listOf("vault-cache"),
            root.list()!!.toList()
        )
        val files = File(root, PasswordVaultCacheStore.CACHE_DIR_NAME).list()!!.sorted()
        assertEquals(listOf("11-22-33-44-55-66.json", "AA-BB-CC-DD-EE-FF.json"), files)

        // Copying A's file over B's filename must not mix entries across addresses.
        val cacheDir = File(root, PasswordVaultCacheStore.CACHE_DIR_NAME)
        val fileA = File(cacheDir, VaultCacheAddress.fileName(addressA))
        val fileB = File(cacheDir, VaultCacheAddress.fileName(addressB))
        val bytesB = fileB.readBytes()
        fileB.writeBytes(fileA.readBytes())
        assertTrue(restarted.read(addressB) is VaultCacheReadResult.Corrupt)
        fileB.writeBytes(bytesB)
        assertEquals(VaultCacheReadResult.Loaded(b), restarted.read(addressB))

        assertTrue(restarted.delete(addressA))
        assertEquals(VaultCacheReadResult.Missing, restarted.read(addressA))
        assertEquals(VaultCacheReadResult.Loaded(b), restarted.read(addressB))
        assertFalse(restarted.delete(addressA))
    }

    @Test
    fun envelopeRoundTripStrictValidationAndLegacyClassification() {
        val root = newRoot()
        val store = PasswordVaultCacheStore(root)
        val meta = buildValidMeta()
        val record = buildValidRecord("Mail")
        val original = entry(
            revision = ULong.MAX_VALUE,
            pending = true,
            device = "KB \"A\"\n\\B",
            savedAt = "2026-12-26T13:14:15Z",
            meta = meta,
            records = listOf(record, buildValidRecord("Alpha"))
        )
        store.write(original)
        val loaded = store.read(addressA)
        assertTrue(loaded is VaultCacheReadResult.Loaded)
        val decoded = (loaded as VaultCacheReadResult.Loaded).entry
        assertEquals(original, decoded)
        assertArrayEquals(meta.raw, decoded.meta.raw)
        assertArrayEquals(record.rawRecord, decoded.records[0].rawRecord)
        assertEquals(ULong.MAX_VALUE, decoded.localRevision)
        assertTrue(decoded.localChangePending)

        val text = store.entryFile(addressA).readText(Charsets.UTF_8)
        val rootObj = BackupJsonParser(text).parse() as BackupJsonValue.JsonObject
        assertEquals(
            listOf(
                "cache_schema", "address", "local_revision", "local_change_pending",
                "saved_at", "device", "vault_meta", "records"
            ),
            rootObj.fields.keys.toList()
        )
        val lowerKeys = rootObj.fields.keys.map { it.lowercase() }
        assertFalse(lowerKeys.any { it.contains("password") || it.contains("secret") || it == "id" })
        val recordKeys = ((rootObj.fields["records"] as BackupJsonValue.JsonArray).items[0]
            as BackupJsonValue.JsonObject).fields.keys.toList()
        assertEquals(listOf("name", "raw_record"), recordKeys)
        assertTrue(text.contains("\"local_revision\": \"18446744073709551615\""))

        // Legacy schema / missing revision classify as Legacy without crashing.
        store.entryFile(addressA).writeText(
            text.replace("\"cache_schema\": 1", "\"cache_schema\": 2")
        )
        assertTrue(store.read(addressA) is VaultCacheReadResult.Legacy)
        store.entryFile(addressA).writeText(
            text.replace("  \"local_revision\": \"18446744073709551615\",\n", "")
        )
        assertTrue(store.read(addressA) is VaultCacheReadResult.Legacy)

        // Tampered/invalid entries classify as Corrupt and stay in place.
        val tampered = listOf(
            text.replace("\"cache_schema\": 1", "\"cache_schema\": \"1\""),
            text.replace("\"local_revision\": \"18446744073709551615\"", "\"local_revision\": \"018\""),
            text.replace("\"local_revision\": \"18446744073709551615\"", "\"local_revision\": \"-1\""),
            text.replace("\"local_change_pending\": true", "\"local_change_pending\": \"true\""),
            text.replace("\"address\": \"$addressA\"", "\"address\": \"$addressB\""),
            text.replace("\"saved_at\": \"2026-12-26T13:14:15Z\"", "\"saved_at\": \"\""),
            text.replace("\"vault_meta\": \"", "\"vault_meta\": \"%%%"),
            text.replace("\"name\": \"Mail\"", "\"name\": \" meta \""),
            text.replace("\"raw_record\": \"", "\"raw_record\": \"%%%"),
            text + "{}",
            "not json"
        )
        for (candidate in tampered) {
            store.entryFile(addressA).writeText(candidate)
            assertTrue("candidate=$candidate", store.read(addressA) is VaultCacheReadResult.Corrupt)
            assertEquals(candidate, store.entryFile(addressA).readText(Charsets.UTF_8))
        }

        // Directory at the entry path is corrupt, not a crash.
        store.entryFile(addressA).delete()
        store.entryFile(addressA).mkdirs()
        assertTrue(store.read(addressA) is VaultCacheReadResult.Corrupt)
    }

    @Test
    fun atomicWriteFailurePreservesPreviousEntryAndCleansTempFiles() {
        val root = newRoot()
        val normal = PasswordVaultCacheStore(root)
        val previous = entry(revision = 3UL, device = "DeviceOne")
        normal.write(previous)
        val file = normal.entryFile(addressA)
        val previousBytes = file.readBytes()
        val cacheDir = File(root, PasswordVaultCacheStore.CACHE_DIR_NAME)

        for (failing in listOf(
            FailingOps(failWrite = true, failReplace = false),
            FailingOps(failWrite = false, failReplace = true)
        )) {
            val failingStore = PasswordVaultCacheStore(root, fileOps = failing)
            try {
                failingStore.write(entry(revision = 4UL, device = "DeviceTwo"))
                fail("Expected IOException")
            } catch (e: IOException) {
                // Expected; message must not contain payload/secret data.
                assertFalse(e.message.orEmpty().contains("Password"))
            }
            assertArrayEquals(previousBytes, file.readBytes())
            assertEquals(VaultCacheReadResult.Loaded(previous), normal.read(addressA))
            assertEquals(listOf("AA-BB-CC-DD-EE-FF.json"), cacheDir.list()!!.toList())
        }
    }

    @Test
    fun importBackupToCacheUsesLocalRevisionPlusOneNotJsonRevision() {
        val current = entry(revision = 10UL, pending = false, device = "Current")
        val v3Revision5 = parsedBackup(revision = 5UL, device = "BackupDevice")
        val applied5 = importBackupToCache(current, v3Revision5, "2026-12-26T13:14:16Z")
        assertTrue(applied5 is ImportBackupToCacheResult.Applied)
        val entry5 = (applied5 as ImportBackupToCacheResult.Applied).entry
        assertEquals(11UL, entry5.localRevision)
        assertTrue(entry5.localChangePending)
        assertEquals(addressA, entry5.address)
        assertEquals(VaultCacheEntry.SCHEMA_VERSION, entry5.schemaVersion)
        assertEquals("BackupDevice", entry5.deviceName)
        assertEquals("2026-12-26T13:14:16Z", entry5.savedAt)
        // Raw metadata/records are preserved byte-for-byte.
        assertArrayEquals(v3Revision5.meta.raw, entry5.meta.raw)
        assertArrayEquals(v3Revision5.records[0].rawRecord, entry5.records[0].rawRecord)
        assertEquals("Imported", entry5.records[0].name)
        // Negative control: JSON revision 5 must not produce 6 or 5.
        assertFalse(entry5.localRevision == 6UL)
        assertFalse(entry5.localRevision == 5UL)

        val v3Revision20 = parsedBackup(revision = 20UL)
        val applied20 = importBackupToCache(current, v3Revision20, "2026-12-26T13:14:17Z")
        val entry20 = (applied20 as ImportBackupToCacheResult.Applied).entry
        assertEquals(11UL, entry20.localRevision)
        assertFalse(entry20.localRevision == 21UL)

        val legacy = parsedBackup(revision = 0UL, legacyV2 = true)
        assertNull(legacy.sourceRevision)
        assertTrue(legacy.isLegacy)
        val appliedLegacy = importBackupToCache(current, legacy, "2026-12-26T13:14:18Z")
        assertTrue(appliedLegacy is ImportBackupToCacheResult.Applied)
        assertEquals(11UL, (appliedLegacy as ImportBackupToCacheResult.Applied).entry.localRevision)
        assertTrue(appliedLegacy.entry.localChangePending)
        assertArrayEquals(legacy.meta.raw, appliedLegacy.entry.meta.raw)
        assertArrayEquals(legacy.records[0].rawRecord, appliedLegacy.entry.records[0].rawRecord)

        // No current cache means no unsynced fallback.
        assertEquals(
            ImportBackupToCacheResult.NoLocalCache,
            importBackupToCache(null, v3Revision5, "now")
        )

        // Overflow safety.
        val maxEntry = current.copy(localRevision = ULong.MAX_VALUE)
        assertTrue(
            importBackupToCache(maxEntry, v3Revision5, "now") is ImportBackupToCacheResult.Rejected
        )
    }

    @Test
    fun pendingAndAcceptedHelpersPreserveRevisionAndValidateMatch() {
        val original = entry(revision = 12UL, pending = false)
        val pending = markLocalChangePending(original)
        assertTrue(pending.localChangePending)
        assertEquals(12UL, pending.localRevision)
        assertTrue(markLocalChangePending(pending).localChangePending)

        val rejected = markAcceptedByKeyboard(pending, 11UL)
        assertTrue(rejected is VaultCacheUpdateResult.Rejected)
        val stillPending = markAcceptedByKeyboard(pending, 13UL)
        assertTrue(stillPending is VaultCacheUpdateResult.Rejected)

        val accepted = markAcceptedByKeyboard(pending, 12UL)
        assertTrue(accepted is VaultCacheUpdateResult.Updated)
        val acceptedEntry = (accepted as VaultCacheUpdateResult.Updated).entry
        assertEquals(12UL, acceptedEntry.localRevision)
        assertFalse(acceptedEntry.localChangePending)
        assertEquals(pending.meta.raw.toList(), acceptedEntry.meta.raw.toList())
    }

    @Test
    fun legacySnapshotReaderReportsPreviewWithoutAttachingToAnyAddress() {
        val root = newRoot()
        val legacyStore = PasswordBackupLocalStore(root)
        val cacheStore = PasswordVaultCacheStore(root)
        assertEquals(
            LegacySnapshotReadResult.Missing,
            LegacyVaultSnapshotReader.read(legacyStore)
        )

        val meta = buildValidMeta()
        val records = listOf(buildValidRecord("Alpha"), buildValidRecord("Mail"))
        val payload = PasswordBackupJson.buildLegacyV2(
            meta, records, "Legacy Device", "2026-12-26T13:14:15Z", base64
        )
        val backup = LocalVaultBackup(
            localSnapshotSchema = LocalVaultBackup.SCHEMA_VERSION,
            savedAt = "2026-12-26T13:14:15Z",
            recordCount = records.size,
            deviceName = "Legacy Device",
            payloadSchemaVersion = PasswordBackupJson.LEGACY_VERSION,
            payload = payload
        )
        legacyStore.write(backup)
        val present = LegacyVaultSnapshotReader.read(legacyStore)
        assertTrue(present is LegacySnapshotReadResult.Present)
        val loaded = present as LegacySnapshotReadResult.Present
        assertEquals(2, loaded.preview.recordCount)
        assertEquals("Legacy Device", loaded.preview.deviceName)
        assertEquals("2026-12-26T13:14:15Z", loaded.preview.exportedAt)
        assertEquals("2026-12-26T13:14:15Z", loaded.preview.savedAt)
        assertNull(loaded.preview.sourceRevision)
        assertTrue(loaded.preview.isLegacy)

        // Detection is read-only: no per-address cache entry is created.
        assertEquals(VaultCacheReadResult.Missing, cacheStore.read(addressA))
        assertEquals(emptyList<String>(), cacheStore.listAddresses())
        assertTrue(legacyStore.read() is LocalBackupReadResult.Loaded)

        legacyStore.snapshotFile.writeText("corrupt legacy")
        assertTrue(LegacyVaultSnapshotReader.read(legacyStore) is LegacySnapshotReadResult.Corrupt)
    }

    @Test
    fun oversizedCacheAndLegacyFilesAreRejectedBeforeReadText() {
        val root = newRoot()
        val cacheStore = PasswordVaultCacheStore(root)
        val oversized = PasswordBackupJson.MAX_JSON_BYTES + 1L
        val cacheFile = cacheStore.entryFile(addressA)
        cacheFile.parentFile?.mkdirs()
        RandomAccessFile(cacheFile, "rw").use { it.setLength(oversized) }
        val cacheRead = cacheStore.read(addressA)
        assertTrue(cacheRead is VaultCacheReadResult.Corrupt)
        assertEquals("Cache entry is too large", (cacheRead as VaultCacheReadResult.Corrupt).reason)

        val legacyStore = PasswordBackupLocalStore(root)
        val legacyFile = legacyStore.snapshotFile
        legacyFile.parentFile?.mkdirs()
        RandomAccessFile(legacyFile, "rw").use { it.setLength(oversized) }
        val legacyRead = legacyStore.read()
        assertTrue(legacyRead is LocalBackupReadResult.Corrupt)
        assertEquals("Snapshot is too large", (legacyRead as LocalBackupReadResult.Corrupt).reason)
        val legacyPreview = LegacyVaultSnapshotReader.read(legacyStore)
        assertTrue(legacyPreview is LegacySnapshotReadResult.Corrupt)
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
                file.writeText("partial secret-free temp")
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
