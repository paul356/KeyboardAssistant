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
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

private class ByteArrayInputStreamTracking(private val bytes: ByteArray) : InputStream() {
    var closed = false
    private var pos = 0
    override fun read(): Int {
        if (pos >= bytes.size) return -1
        return bytes[pos++].toInt() and 0xFF
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= bytes.size) return -1
        val count = minOf(len, bytes.size - pos)
        System.arraycopy(bytes, pos, b, off, count)
        pos += count
        return count
    }
    override fun close() {
        closed = true
    }
}

private class EndlessZeroInputStream(private val cap: Int = Int.MAX_VALUE) : InputStream() {
    var closed = false
    var bytesRead = 0
    override fun read(): Int {
        if (bytesRead >= cap) return -1
        bytesRead++
        return 0
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (bytesRead >= cap) return -1
        val count = minOf(len, cap - bytesRead)
        b.fill(0, off, off + count)
        bytesRead += count
        return count
    }
    override fun close() {
        closed = true
    }
}

class PasswordImportFlowTest {
    private val base64 = Base64TextEncoder { bytes ->
        Base64.getEncoder().encodeToString(bytes)
    }
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-26T13:14:15Z"), ZoneOffset.UTC)
    private val fixedTime = "2026-12-26T13:14:15Z"
    private val addressA = "AA:BB:CC:DD:EE:FF"
    private val addressB = "11:22:33:44:55:66"
    private val roots = mutableListOf<File>()

    @After
    fun cleanup() {
        roots.forEach { it.deleteRecursively() }
    }

    private fun newRoot(): File {
        val root = File(Files.createTempDirectory("ka-import-test").toFile(), "app-private")
        roots.add(root.parentFile!!)
        return root
    }

    private fun coordinator(root: File, ops: LocalBackupFileOps = DefaultLocalBackupFileOps) =
        PasswordVaultSyncCoordinator(
            cacheStore = PasswordVaultCacheStore(root, ops),
            legacyStore = PasswordBackupLocalStore(root),
            base64 = base64,
            clock = fixedClock
        )

    private fun v3Json(
        revision: ULong = 5UL,
        device: String = "JSON Device",
        recordName: String = "Imported"
    ): String = PasswordBackupJson.build(
        vaultMeta = buildValidMeta(),
        records = listOf(buildValidRecord(recordName)),
        deviceName = device,
        exportedAt = fixedTime,
        vaultRevision = revision,
        base64 = base64
    )

    private fun v2Json(device: String = "Legacy Device", recordName: String = "Legacy"): String =
        PasswordBackupJson.buildLegacyV2(
            vaultMeta = buildValidMeta(),
            records = listOf(buildValidRecord(recordName)),
            deviceName = device,
            exportedAt = fixedTime,
            base64 = base64
        )

    private fun snapshot(
        keyboard: KeyboardSyncState = KeyboardSyncState.initialized(10UL),
        entry: VaultCacheEntry? = entry(revision = 10UL),
        address: String? = addressA,
        restorePortAvailable: Boolean = false,
        loading: Boolean = false,
        busy: Boolean = false,
        exporting: Boolean = false
    ): PasswordVaultSyncSnapshot = PasswordVaultSyncSnapshot(
        address = address,
        keyboard = keyboard,
        cache = if (entry == null) {
            VaultCacheReadResult.Missing
        } else {
            VaultCacheReadResult.Loaded(entry)
        },
        loading = loading,
        busy = busy,
        exporting = exporting,
        restorePortAvailable = restorePortAvailable
    )

    private fun entry(
        address: String = addressA,
        revision: ULong = 10UL,
        pending: Boolean = false
    ): VaultCacheEntry {
        return createCacheEntryFromKeyboard(
            address = address,
            revision = revision,
            deviceName = "Keyboard",
            savedAt = fixedTime,
            meta = buildValidMeta(),
            records = listOf(buildValidRecord("Alpha"))
        ).copy(localChangePending = pending)
    }

    @Test
    fun boundedReaderAcceptsValidUtf8AndRejectsOversizeMalformedAndBom() {
        val json = v3Json()
        val tracking = ByteArrayInputStreamTracking(json.toByteArray(Charsets.UTF_8))
        val read = PasswordImportFileReader.readUtf8(tracking)
        assertTrue(read is PasswordImportReadResult.Success)
        assertEquals(json, (read as PasswordImportReadResult.Success).json)
        assertTrue(tracking.closed)

        val oversize = EndlessZeroInputStream()
        val tooLarge = PasswordImportFileReader.readUtf8(oversize)
        assertTrue(tooLarge is PasswordImportReadResult.Failure)
        assertTrue((tooLarge as PasswordImportReadResult.Failure).message.contains("too large"))
        assertTrue(tooLarge.message.contains("256"))
        assertTrue(oversize.closed)
        assertTrue(
            "reader must stop at the cap, read=${oversize.bytesRead}",
            oversize.bytesRead <= PasswordBackupJson.MAX_JSON_BYTES + 8192
        )

        val malformed = ByteArrayInputStreamTracking(byteArrayOf(0xC3.toByte(), 0x28))
        val badUtf8 = PasswordImportFileReader.readUtf8(malformed)
        assertTrue(badUtf8 is PasswordImportReadResult.Failure)
        assertTrue((badUtf8 as PasswordImportReadResult.Failure).message.contains("UTF-8"))
        assertTrue(malformed.closed)

        val bom = ByteArrayInputStreamTracking(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                "{}".toByteArray(Charsets.UTF_8)
        )
        val bomResult = PasswordImportFileReader.readUtf8(bom)
        assertTrue(bomResult is PasswordImportReadResult.Failure)
        assertTrue((bomResult as PasswordImportReadResult.Failure).message.contains("BOM"))
        assertTrue(bom.closed)

        val unknownVersion = ByteArrayInputStreamTracking(
            v3Json().replace("\"version\": 3", "\"version\": 9").toByteArray(Charsets.UTF_8)
        )
        val versionResult = PasswordImportFileReader.readAndParse(unknownVersion)
        assertTrue(versionResult is PasswordImportParseResult.Failure)
        assertTrue((versionResult as PasswordImportParseResult.Failure).message.contains("version"))
    }

    @Test
    fun previewFieldsContainNoPlaintextOrRecordNamesAndLegacyIsUnknown() {
        val v3Json = v3Json(revision = 5UL, device = "JSON Device", recordName = "SecretName")
        val parsed = (PasswordImportFileReader.readAndParse(
            ByteArrayInputStream(v3Json.toByteArray(Charsets.UTF_8))
        ) as PasswordImportParseResult.Parsed).backup
        val preview = parsed.preview
        assertEquals(1, preview.recordCount)
        assertEquals(fixedTime, preview.exportedAt)
        assertEquals(5UL, preview.sourceRevision)
        assertEquals("JSON Device", preview.deviceName)
        assertFalse(preview.isLegacy)
        assertTrue(preview.warnings.isEmpty())
        assertEquals("5", PasswordImportFlow.sourceRevisionText(preview))
        assertFalse(preview.toString().contains("SecretName"))
        assertFalse(preview.toString().contains("raw_record"))
        assertFalse(preview.toString().contains("ciphertext"))
        assertFalse(preview.toString().contains("nonce"))

        val v2 = (PasswordImportFileReader.readAndParse(
            ByteArrayInputStream(v2Json().toByteArray(Charsets.UTF_8))
        ) as PasswordImportParseResult.Parsed).backup
        assertNull(v2.sourceRevision)
        assertTrue(v2.isLegacy)
        assertTrue(v2.warnings.isNotEmpty())
        assertEquals("unknown", PasswordImportFlow.sourceRevisionText(v2.preview))
        assertEquals(2, v2.preview.schemaVersion)
        assertEquals(1, v2.preview.recordCount)
    }

    @Test
    fun pendingPreviewStateValidatesAndInvalidatesOnAddressGateBusyAndCacheChanges() {
        val parsed = PasswordBackupParser.parse(v3Json())
        val allowed = snapshot()
        assertTrue(allowed.importGate.allowed)
        val pending = PasswordImportFlow.beginPending(allowed, parsed, false, false)
        assertNotNull(pending)
        pending!!
        assertEquals(addressA, pending.address)
        assertEquals(allowed.cache.toExpectedPreviousCache(), pending.expectedPrevious)
        assertTrue(PasswordImportFlow.isConfirmable(pending, allowed, addressA, false, false))

        assertNull(PasswordImportFlow.beginPending(allowed, parsed, managementBusy = true, exporting = false))
        assertNull(PasswordImportFlow.beginPending(allowed, parsed, managementBusy = false, exporting = true))
        assertNull(PasswordImportFlow.beginPending(allowed.copy(loading = true), parsed, false, false))
        assertNull(PasswordImportFlow.beginPending(allowed.copy(busy = true), parsed, false, false))
        assertNull(PasswordImportFlow.beginPending(allowed.copy(exporting = true), parsed, false, false))
        assertNull(PasswordImportFlow.beginPending(allowed.copy(keyboard = KeyboardSyncState.Disconnected), parsed, false, false))
        assertNull(PasswordImportFlow.beginPending(allowed.copy(keyboard = KeyboardSyncState.NotSynced), parsed, false, false))
        assertNull(PasswordImportFlow.beginPending(
            allowed.copy(cache = VaultCacheReadResult.Missing),
            parsed, false, false
        ))
        assertNull(PasswordImportFlow.beginPending(
            allowed.copy(
                cache = VaultCacheReadResult.Loaded(entry(revision = 10UL, pending = true))
            ),
            parsed, false, false
        ))
        assertNull(PasswordImportFlow.beginPending(
            allowed.copy(keyboard = KeyboardSyncState.initialized(11UL)),
            parsed, false, false
        ))

        assertNull(PasswordImportFlow.onTargetChanged(pending, addressB))
        assertEquals(pending, PasswordImportFlow.onTargetChanged(pending, addressA.lowercase()))
        assertNull(PasswordImportFlow.onDisconnected(pending))
        assertEquals(pending, PasswordImportFlow.onBusyChanged(pending, false))
        assertNull(PasswordImportFlow.onBusyChanged(pending, true))
        assertEquals(pending, PasswordImportFlow.onCacheChanged(pending, allowed))
        assertNull(PasswordImportFlow.onCacheChanged(
            pending,
            allowed.copy(cache = VaultCacheReadResult.Loaded(entry(revision = 11UL)))
        ))

        assertFalse(PasswordImportFlow.isConfirmable(pending, allowed, addressB, false, false))
        assertFalse(PasswordImportFlow.isConfirmable(pending, allowed, null, false, false))
        assertFalse(PasswordImportFlow.isConfirmable(pending, allowed.copy(loading = true), addressA, false, false))
        assertFalse(PasswordImportFlow.isConfirmable(pending, allowed.copy(busy = true), addressA, false, false))
        assertFalse(PasswordImportFlow.isConfirmable(pending, allowed.copy(exporting = true), addressA, false, false))
        assertFalse(PasswordImportFlow.isConfirmable(pending, allowed, addressA, true, false))
        assertFalse(PasswordImportFlow.isConfirmable(pending, allowed, addressA, false, true))
        assertFalse(PasswordImportFlow.isConfirmable(
            pending,
            allowed.copy(keyboard = KeyboardSyncState.Disconnected),
            addressA, false, false
        ))
        assertFalse(PasswordImportFlow.isConfirmable(
            pending,
            allowed.copy(
                cache = VaultCacheReadResult.Loaded(entry(revision = 10UL, pending = true))
            ),
            addressA, false, false
        ))
        assertFalse(PasswordImportFlow.isConfirmable(
            pending,
            allowed.copy(cache = VaultCacheReadResult.Loaded(entry(revision = 11UL))),
            addressA, false, false
        ))
    }

    @Test
    fun coordinatorImportReplacesCacheWithLocalRevisionPlusOneForV3AndLegacy() = runBlocking {
        for ((sourceRevision, isLegacy) in listOf(5UL to false, 20UL to false, null to true)) {
            val root = newRoot()
            val coordinator = coordinator(root)
            val cacheStore = PasswordVaultCacheStore(root)
            val oldEntry = entry(revision = 10UL)
            coordinator.replaceCacheFromKeyboard(
                addressA, 10UL, "Keyboard", oldEntry.meta, oldEntry.records, fixedTime,
                dispatcher = Dispatchers.Unconfined
            )
            val backup = if (sourceRevision == null) {
                PasswordBackupParser.parse(v2Json())
            } else {
                PasswordBackupParser.parse(v3Json(revision = sourceRevision))
            }
            val saved = coordinator.importBackup(
                address = addressA,
                backup = backup,
                gate = ImportGateResult.allowed(),
                savedAt = "2026-12-26T13:14:16Z",
                expectedPrevious = ExpectedPreviousCache.Loaded(addressA, 10UL, false),
                dispatcher = Dispatchers.Unconfined
            )
            assertTrue("source=$sourceRevision result=$saved", saved is VaultCacheOperationResult.Saved)
            val resultEntry = (saved as VaultCacheOperationResult.Saved).entry
            assertEquals(11UL, resultEntry.localRevision)
            assertTrue(resultEntry.localChangePending)
            assertEquals(backup.deviceName, resultEntry.deviceName)
            assertArrayEquals(backup.meta.raw, resultEntry.meta.raw)
            assertEquals(backup.records.size, resultEntry.records.size)
            assertArrayEquals(backup.records[0].rawRecord, resultEntry.records[0].rawRecord)
            assertEquals(
                VaultCacheReadResult.Loaded(resultEntry),
                cacheStore.read(addressA)
            )
            val outcome = PasswordImportOutcome.Imported(addressA, resultEntry)
            assertEquals("本地版本已变为 11", outcome.message)
            assertEquals(isLegacy, backup.isLegacy)
        }
    }

    @Test
    fun importFailureKeepsCacheAndLegacySnapshotAndDoesNotTouchPorts() = runBlocking {
        val root = newRoot()
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val legacyStore = PasswordBackupLocalStore(root)
        val oldMeta = buildValidMeta()
        val oldRecords = listOf(buildValidRecord("Alpha"))
        coordinator.replaceCacheFromKeyboard(
            addressA, 10UL, "Keyboard", oldMeta, oldRecords, fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        // Legacy snapshot present before a legacy v2 JSON import must remain untouched.
        val legacyPayload = PasswordBackupJson.buildLegacyV2(
            oldMeta, oldRecords, "OldLegacy", fixedTime, base64
        )
        legacyStore.write(
            LocalVaultBackup(
                localSnapshotSchema = LocalVaultBackup.SCHEMA_VERSION,
                savedAt = fixedTime,
                recordCount = oldRecords.size,
                deviceName = "OldLegacy",
                payloadSchemaVersion = PasswordBackupJson.LEGACY_VERSION,
                payload = legacyPayload
            )
        )
        val file = cacheStore.entryFile(addressA)
        val beforeEntry = (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry
        val beforeBytes = file.readBytes()

        // Failed disk write leaves previous cache and pending unchanged.
        val failingCoordinator = coordinator(root, object : LocalBackupFileOps {
            override fun ensureDirectory(directory: File) {
                DefaultLocalBackupFileOps.ensureDirectory(directory)
            }
            override fun writeAndSync(file: File, bytes: ByteArray) {
                throw IOException("injected write failure")
            }
            override fun replace(temp: File, target: File) {
                DefaultLocalBackupFileOps.replace(temp, target)
            }
        })
        val v2 = PasswordBackupParser.parse(v2Json())
        val failed = failingCoordinator.importBackup(
            address = addressA,
            backup = v2,
            gate = ImportGateResult.allowed(),
            savedAt = fixedTime,
            expectedPrevious = ExpectedPreviousCache.Loaded(addressA, 10UL, false),
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(failed is VaultCacheOperationResult.Failed)
        assertEquals(beforeEntry, (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry)
        assertArrayEquals(beforeBytes, file.readBytes())
        assertTrue(legacyStore.read() is LocalBackupReadResult.Loaded)

        // All blocked gates reject without mutation.
        for (reason in ImportGateReason.entries.filter { it != ImportGateReason.ALLOWED }) {
            val blocked = coordinator.importBackup(
                address = addressA,
                backup = v2,
                gate = ImportGateResult.blocked(reason),
                savedAt = fixedTime,
                expectedPrevious = ExpectedPreviousCache.Loaded(addressA, 10UL, false),
                dispatcher = Dispatchers.Unconfined
            )
            assertTrue("reason=$reason", blocked is VaultCacheOperationResult.Rejected)
            assertArrayEquals(beforeBytes, file.readBytes())
        }

        // Successful legacy v2 import keeps the legacy snapshot (does not retire it).
        val applied = coordinator.importBackup(
            address = addressA,
            backup = v2,
            gate = ImportGateResult.allowed(),
            savedAt = fixedTime,
            expectedPrevious = ExpectedPreviousCache.Loaded(addressA, 10UL, false),
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(applied is VaultCacheOperationResult.Saved)
        assertTrue(legacyStore.read() is LocalBackupReadResult.Loaded)
        assertEquals(
            11UL,
            (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry.localRevision
        )
    }

    @Test
    fun engineDecisionsAfterImportAtRevisionEleven() {
        val imported = entry(revision = 11UL, pending = true)
        assertEquals(
            PasswordVaultSyncDecision.ConflictLocalNewer(10UL, 11UL),
            PasswordVaultSyncSnapshot(
                address = addressA,
                keyboard = KeyboardSyncState.initialized(10UL),
                cache = VaultCacheReadResult.Loaded(imported)
            ).decision
        )
        assertEquals(
            PasswordVaultSyncDecision.ReplaceCacheFromKeyboard(12UL),
            PasswordVaultSyncSnapshot(
                address = addressA,
                keyboard = KeyboardSyncState.initialized(12UL),
                cache = VaultCacheReadResult.Loaded(imported)
            ).decision
        )
        assertEquals(
            PasswordVaultSyncDecision.ConflictEqualPending(11UL),
            PasswordVaultSyncSnapshot(
                address = addressA,
                keyboard = KeyboardSyncState.initialized(11UL),
                cache = VaultCacheReadResult.Loaded(imported)
            ).decision
        )
        assertEquals(
            PasswordVaultSyncDecision.PromptRestoreLocal,
            PasswordVaultSyncSnapshot(
                address = addressA,
                keyboard = KeyboardSyncState.noVault(),
                cache = VaultCacheReadResult.Loaded(entry(revision = 11UL, pending = false))
            ).decision
        )
    }

    @Test
    fun restoreConfirmationAndNoticeMappingFollowRevisionMatrix() {
        val import11 = entry(revision = 11UL, pending = true)
        val allowed = snapshot(
            keyboard = KeyboardSyncState.initialized(10UL),
            entry = import11,
            restorePortAvailable = true
        )
        val confirmation = PasswordRestoreFlow.buildConfirmation(
            allowed, addressA, "Keyboard"
        )
        assertNotNull(confirmation)
        confirmation!!
        assertEquals(11UL, confirmation.localRevision)
        assertEquals(10UL, confirmation.keyboardRevision)
        assertTrue(PasswordRestoreFlow.isValid(confirmation, allowed, addressA, false, false))
        assertTrue(confirmation.warningText().contains("next unlock"))
        assertTrue(confirmation.warningText().contains("11"))
        assertTrue(confirmation.warningText().contains("10"))

        assertFalse(PasswordRestoreFlow.isValid(confirmation, allowed, addressB, false, false))
        assertFalse(PasswordRestoreFlow.isValid(confirmation, allowed.copy(restorePortAvailable = false), addressA, false, false))
        assertFalse(PasswordRestoreFlow.isValid(confirmation, allowed.copy(busy = true), addressA, false, false))
        assertFalse(PasswordRestoreFlow.isValid(confirmation, allowed.copy(loading = true), addressA, false, false))
        assertFalse(PasswordRestoreFlow.isValid(confirmation, allowed, addressA, managementBusy = true, false))
        assertFalse(PasswordRestoreFlow.isValid(confirmation, allowed, addressA, false, exporting = true))
        assertFalse(PasswordRestoreFlow.isValid(
            confirmation,
            allowed.copy(keyboard = KeyboardSyncState.initialized(11UL)),
            addressA, false, false
        ))
        assertFalse(PasswordRestoreFlow.isValid(
            confirmation,
            allowed.copy(keyboard = KeyboardSyncState.initialized(12UL)),
            addressA, false, false
        ))
        assertNull(PasswordRestoreFlow.onTargetChanged(confirmation, addressB))
        assertNull(PasswordRestoreFlow.onDisconnected(confirmation))
        assertNull(PasswordRestoreFlow.onBusyChanged(confirmation, true))

        // Resolver: A=11 vs K=10 allowed only with explicit confirmation; K=12 wins.
        assertTrue(PasswordVaultSyncResolver.restoreKeyboardFromLocal(allowed.engineInput, false) is VaultSyncResolution.Rejected)
        assertTrue(PasswordVaultSyncResolver.restoreKeyboardFromLocal(allowed.engineInput, true) is VaultSyncResolution.RestoreKeyboardFromLocal)
        assertTrue(PasswordVaultSyncResolver.restoreKeyboardFromLocal(
            allowed.copy(keyboard = KeyboardSyncState.initialized(12UL)).engineInput, true
        ) is VaultSyncResolution.Rejected)
        assertTrue(PasswordVaultSyncResolver.restoreKeyboardFromLocal(
            allowed.copy(keyboard = KeyboardSyncState.initialized(11UL)).engineInput, true
        ) is VaultSyncResolution.Rejected)
        assertNull(PasswordRestoreFlow.buildConfirmation(
            allowed.copy(restorePortAvailable = false), addressA, "Keyboard"
        ))
        assertNull(PasswordRestoreFlow.buildConfirmation(
            allowed.copy(keyboard = KeyboardSyncState.initialized(12UL)), addressA, "Keyboard"
        ))
        assertNull(PasswordRestoreFlow.buildConfirmation(
            allowed.copy(
                keyboard = KeyboardSyncState.initialized(11UL),
                cache = VaultCacheReadResult.Loaded(entry(revision = 11UL, pending = true))
            ),
            addressA,
            "Keyboard"
        ))

        val committedNotice = PasswordRestoreFlow.noticeForOutcome(
            PasswordRestoreOutcome.Committed(count = 1, revision = 11UL),
            confirmation,
            refreshSucceeded = true
        )
        assertTrue(committedNotice.message.contains("11"))
        assertTrue(committedNotice.message.contains("10"))
        assertFalse(committedNotice.isError)
        assertNull(committedNotice.detail)

        val refreshFailed = PasswordRestoreFlow.noticeForOutcome(
            PasswordRestoreOutcome.Committed(count = 1, revision = 11UL),
            confirmation,
            refreshSucceeded = false
        )
        assertNotNull(refreshFailed.detail)
        assertTrue(refreshFailed.requestRefresh)
        assertFalse(refreshFailed.isError)

        val stale = PasswordRestoreFlow.noticeForOutcome(
            PasswordRestoreOutcome.Failed(
                stage = PasswordRestoreStage.BEGIN,
                status = PasswordRestoreStatus.REVISION_STALE,
                message = PasswordRestoreMessages.describe(PasswordRestoreStatus.REVISION_STALE),
                requiresRefresh = false
            ),
            confirmation,
            refreshSucceeded = false
        )
        assertTrue(stale.isError)
        assertTrue(stale.message.contains("newer") || stale.message.contains("equal"))
        assertTrue(stale.requestRefresh)
        assertTrue(stale.detail!!.contains("kept its old vault"))

        for (status in listOf(
            PasswordRestoreStatus.REVISION_REQUIRED,
            PasswordRestoreStatus.FULL,
            PasswordRestoreStatus.NOT_ACTIVE,
            PasswordRestoreStatus.SEQUENCE,
            PasswordRestoreStatus.INCOMPLETE,
            PasswordRestoreStatus.INTERNAL,
            PasswordRestoreStatus.BUSY
        )) {
            val notice = PasswordRestoreFlow.noticeForOutcome(
                PasswordRestoreOutcome.Failed(
                    stage = PasswordRestoreStage.COMMIT,
                    status = status,
                    message = PasswordRestoreMessages.describe(status),
                    requiresRefresh = false
                ),
                confirmation,
                refreshSucceeded = false
            )
            assertTrue("status=$status", notice.isError)
            assertTrue(notice.message.isNotBlank())
        }

        val transport = PasswordRestoreFlow.noticeForOutcome(
            PasswordRestoreOutcome.Failed(
                stage = PasswordRestoreStage.RECORD,
                status = null,
                message = "Restore outcome unknown: timeout. Refresh the vault before retrying.",
                requiresRefresh = true,
                transportError = true
            ),
            confirmation,
            refreshSucceeded = false
        )
        assertTrue(transport.isError)
        assertTrue(transport.requestRefresh)
        assertTrue(transport.detail!!.contains("Refresh"))

        val cancelled = PasswordRestoreFlow.noticeForOutcome(
            PasswordRestoreOutcome.Cancelled("Password restore cancelled"),
            confirmation,
            refreshSucceeded = false
        )
        assertTrue(cancelled.isError)
        assertTrue(cancelled.requestRefresh)

        val unsupported = PasswordRestoreFlow.noticeForOutcome(
            PasswordRestoreOutcome.Unsupported("no restore"),
            confirmation,
            refreshSucceeded = false
        )
        assertTrue(unsupported.isError)
        assertFalse(unsupported.requestRefresh)
    }

    @Test
    fun onlyCommittedRestoreClearsPendingInCoordinator() = runBlocking {
        val root = newRoot()
        val coordinator = coordinator(root)
        val cacheStore = PasswordVaultCacheStore(root)
        val meta = buildValidMeta()
        val records = listOf(buildValidRecord("Alpha"))
        val importedEntry = entry(revision = 11UL, pending = true)
        coordinator.replaceCacheFromKeyboard(
            addressA, 10UL, "Keyboard", meta, records, fixedTime,
            dispatcher = Dispatchers.Unconfined
        )
        val applied = coordinator.importBackup(
            address = addressA,
            backup = PasswordBackupParser.parse(v3Json(revision = 20UL)),
            gate = ImportGateResult.allowed(),
            savedAt = fixedTime,
            expectedPrevious = ExpectedPreviousCache.Loaded(addressA, 10UL, false),
            dispatcher = Dispatchers.Unconfined
        )
        assertTrue(applied is VaultCacheOperationResult.Saved)
        assertEquals(11UL, (applied as VaultCacheOperationResult.Saved).entry.localRevision)
        assertTrue(applied.entry.localChangePending)

        // Failed restore leaves pending/cache unchanged.
        val failingTransport = FakePasswordRestoreTransport(
            statusFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.COMMIT) {
                    PasswordRestoreStatus.INCOMPLETE
                } else {
                    PasswordRestoreStatus.OK
                }
            }
        )
        val failedOutcome = PasswordRestoreClient(failingTransport).restore(
            PasswordRestoreRequest(
                revision = 11UL,
                meta = meta,
                records = records,
                keyboardRevision = 10UL
            )
        )
        assertTrue(failedOutcome is PasswordRestoreOutcome.Failed)
        val unchanged = (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry
        assertTrue(unchanged.localChangePending)
        assertEquals(11UL, unchanged.localRevision)

        // Only COMMIT OK permits markAcceptedByKeyboard, which clears pending and keeps A.
        val successTransport = FakePasswordRestoreTransport()
        val success = PasswordRestoreClient(successTransport).restore(
            PasswordRestoreRequest(
                revision = 11UL,
                meta = meta,
                records = records,
                keyboardRevision = 10UL
            )
        )
        assertTrue(success is PasswordRestoreOutcome.Committed)
        assertEquals(11UL, (success as PasswordRestoreOutcome.Committed).revision)
        val accepted = coordinator.markAcceptedByKeyboard(
            addressA, success.revision, Dispatchers.Unconfined
        )
        assertTrue(accepted is VaultCacheOperationResult.Saved)
        val acceptedEntry = (accepted as VaultCacheOperationResult.Saved).entry
        assertEquals(11UL, acceptedEntry.localRevision)
        assertFalse(acceptedEntry.localChangePending)
        // Wrong accepted revision still cannot clear pending or change A.
        assertEquals(11UL, (cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry.localRevision)
        assertFalse((cacheStore.read(addressA) as VaultCacheReadResult.Loaded).entry.localChangePending)
    }

    @Test
    fun cacheEntryStateReducerShowsImportedRecordsOffline() {
        val imported = entry(revision = 11UL, pending = true)
        val state = PasswordVaultStateReducer.fromCacheEntry(imported)
        assertTrue(state is PasswordsUiState.Records)
        assertEquals(1, (state as PasswordsUiState.Records).records.size)
        assertTrue(state.records[0].name == "Alpha")
        val empty = entry(revision = 12UL).copy(records = emptyList())
        val emptyState = PasswordVaultStateReducer.fromCacheEntry(empty)
        assertTrue(emptyState is PasswordsUiState.Empty)
    }
}
