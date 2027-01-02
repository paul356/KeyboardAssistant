// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordVaultSyncEngineTest {

    private val addressA = "AA:BB:CC:DD:EE:FF"
    private val addressB = "11:22:33:44:55:66"

    private fun entry(
        address: String = addressA,
        revision: ULong = 5UL,
        pending: Boolean = false
    ): VaultCacheEntry {
        return createCacheEntryFromKeyboard(
            address = address,
            revision = revision,
            deviceName = "Keyboard",
            savedAt = "2026-12-26T13:14:15Z",
            meta = buildValidMeta(),
            records = listOf(buildValidRecord("Alpha"))
        ).copy(localChangePending = pending)
    }

    private fun loaded(entry: VaultCacheEntry): VaultCacheReadResult =
        VaultCacheReadResult.Loaded(entry)

    private fun input(
        keyboard: KeyboardSyncState,
        cache: VaultCacheReadResult = VaultCacheReadResult.Missing,
        legacy: SyncLegacySnapshotState = SyncLegacySnapshotState.Absent
    ): PasswordVaultSyncInput = PasswordVaultSyncInput(keyboard, cache, legacy)

    private fun gateInput(
        connected: Boolean = true,
        readSucceeded: Boolean = true,
        revisionSupported: Boolean = true,
        hasVault: Boolean = true,
        keyboardRevision: ULong? = 5UL,
        cache: VaultCacheReadResult = loaded(entry(revision = 5UL)),
        loading: Boolean = false,
        busy: Boolean = false,
        expectedAddress: String? = addressA
    ): ImportGateInput = ImportGateInput(
        connected = connected,
        readSucceeded = readSucceeded,
        revisionSupported = revisionSupported,
        hasVault = hasVault,
        keyboardRevision = keyboardRevision,
        cache = cache,
        loading = loading,
        busy = busy,
        expectedAddress = expectedAddress
    )

    @Test
    fun revisionResultMapperNeverTreatsErrorAsUnsupportedFirmware() {
        assertEquals(
            KeyboardSyncState.initialized(42UL),
            KeyboardSyncStateMapper.fromRevisionResult(VaultRevisionResult.Supported(42UL))
        )
        assertEquals(
            KeyboardSyncState.revisionUnsupported(),
            KeyboardSyncStateMapper.fromRevisionResult(VaultRevisionResult.Unsupported)
        )
        assertEquals(
            KeyboardSyncState.NotSynced,
            KeyboardSyncStateMapper.fromRevisionResult(VaultRevisionResult.Error("timeout"))
        )
        assertEquals(
            KeyboardSyncState.NotSynced,
            KeyboardSyncStateMapper.fromRevisionResult(VaultRevisionResult.Cancelled("cancelled"))
        )
        // Transient kind-3 errors are retryable, not firmware-unsupported.
        val retryable = KeyboardSyncStateMapper.fromRevisionResult(
            VaultRevisionResult.Error("GATT read failed (status=5)")
        )
        assertTrue(retryable !is KeyboardSyncState.FirmwareUnsupported)
        assertEquals(KeyboardSyncState.NotSynced, retryable)
    }

    @Test
    fun disconnectedNotSyncedAndUnsupportedFirmwarePreserveCache() {
        val cache = loaded(entry())
        assertEquals(
            PasswordVaultSyncDecision.Disconnected,
            PasswordVaultSyncEngine.evaluate(input(KeyboardSyncState.Disconnected, cache))
        )
        assertEquals(
            PasswordVaultSyncDecision.NotSynced,
            PasswordVaultSyncEngine.evaluate(input(KeyboardSyncState.NotSynced, cache))
        )
        assertEquals(
            PasswordVaultSyncDecision.UnsupportedFirmware,
            PasswordVaultSyncEngine.evaluate(input(KeyboardSyncState.FirmwareUnsupported, cache))
        )
        assertEquals(
            PasswordVaultSyncDecision.UnsupportedFirmware,
            PasswordVaultSyncEngine.evaluate(
                input(KeyboardSyncState.revisionUnsupported(), cache)
            )
        )
        // Unsupported firmware never mutates or drops the per-address cache.
        assertEquals(cache, input(KeyboardSyncState.revisionUnsupported(), cache).cache)

        assertEquals(
            ImportGateReason.DISCONNECTED,
            ImportGate.evaluate(gateInput(connected = false)).reason
        )
        assertEquals(
            ImportGateReason.NOT_SYNCED,
            ImportGate.evaluate(gateInput(readSucceeded = false)).reason
        )
        assertEquals(
            ImportGateReason.UNSUPPORTED_FIRMWARE,
            ImportGate.evaluate(gateInput(revisionSupported = false)).reason
        )

        // Negative control: an unsupported revision never falls back to a timestamp,
        // backup revision field, or cached guess.
        val snapshot = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.revisionUnsupported(),
            cache = cache
        )
        assertEquals(PasswordVaultSyncDecision.UnsupportedFirmware, snapshot.decision)
        assertTrue(snapshot.firmwareUnsupported)
        assertFalse(snapshot.exportGate.allowed)
        assertEquals(ExportGateReason.UNSUPPORTED_FIRMWARE, snapshot.exportGate.reason)
        assertFalse(snapshot.importGate.allowed)
        assertEquals(ImportGateReason.UNSUPPORTED_FIRMWARE, snapshot.importGate.reason)
        val readUnsupported = snapshot.copy(keyboard = KeyboardSyncState.FirmwareUnsupported)
        assertFalse(readUnsupported.importGate.allowed)
        assertEquals(ImportGateReason.UNSUPPORTED_FIRMWARE, readUnsupported.importGate.reason)
    }

    @Test
    fun noCacheInitializesFromKeyboardAndLegacyNeedsExplicitConfirmation() {
        assertEquals(
            PasswordVaultSyncDecision.InitializeCacheFromKeyboard,
            PasswordVaultSyncEngine.evaluate(
                input(KeyboardSyncState.initialized(5UL), VaultCacheReadResult.Missing)
            )
        )
        assertEquals(
            PasswordVaultSyncDecision.LegacySnapshotConfirmationRequired,
            PasswordVaultSyncEngine.evaluate(
                input(
                    KeyboardSyncState.initialized(5UL),
                    VaultCacheReadResult.Missing,
                    SyncLegacySnapshotState.Present(confirmed = false)
                )
            )
        )
        assertEquals(
            PasswordVaultSyncDecision.InitializeCacheAndRetireLegacy,
            PasswordVaultSyncEngine.evaluate(
                input(
                    KeyboardSyncState.initialized(5UL),
                    VaultCacheReadResult.Missing,
                    SyncLegacySnapshotState.Present(confirmed = true)
                )
            )
        )

        // Cancel leaves the legacy snapshot present and the cache absent.
        val preview = LegacySnapshotPreview(
            recordCount = 2,
            exportedAt = "2026-12-26T13:14:15Z",
            deviceName = "Legacy",
            savedAt = "2026-12-26T13:14:15Z"
        )
        val legacyPresent = LegacySnapshotReadResult.Present(
            preview,
            LocalVaultBackup(
                localSnapshotSchema = 1,
                savedAt = preview.savedAt,
                recordCount = 2,
                deviceName = "Legacy",
                payloadSchemaVersion = 2,
                payload = "{}"
            )
        )
        val snapshot = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.initialized(5UL),
            cache = VaultCacheReadResult.Missing,
            legacySnapshot = legacyPresent,
            legacyMigrationConfirmed = false
        )
        assertEquals(
            PasswordVaultSyncDecision.LegacySnapshotConfirmationRequired,
            snapshot.decision
        )
        val confirmed = PasswordVaultSyncStateReducer.onLegacyMigrationConfirmed(snapshot)
        assertEquals(PasswordVaultSyncDecision.InitializeCacheAndRetireLegacy, confirmed.decision)
        val cancelled = PasswordVaultSyncStateReducer.onLegacyMigrationCancelled(confirmed)
        assertEquals(
            PasswordVaultSyncDecision.LegacySnapshotConfirmationRequired,
            cancelled.decision
        )
        assertEquals(legacyPresent, cancelled.legacySnapshot)
        assertEquals(VaultCacheReadResult.Missing, cancelled.cache)

        // A legacy snapshot does not affect the decision once a cache exists.
        assertEquals(
            PasswordVaultSyncDecision.CleanSynced(5UL),
            PasswordVaultSyncEngine.evaluate(
                input(
                    KeyboardSyncState.initialized(5UL),
                    loaded(entry(revision = 5UL)),
                    SyncLegacySnapshotState.Present(confirmed = false)
                )
            )
        )
    }

    @Test
    fun legacyConfirmationPolicyConvergesAfterSerializedRefreshAndRejectsInvalidTarget() {
        val preview = LegacySnapshotPreview(
            recordCount = 2,
            exportedAt = "2026-12-26T13:14:15Z",
            deviceName = "Legacy",
            savedAt = "2026-12-26T13:14:15Z"
        )
        val legacyPresent = LegacySnapshotReadResult.Present(
            preview,
            LocalVaultBackup(
                localSnapshotSchema = 1,
                savedAt = preview.savedAt,
                recordCount = 2,
                deviceName = "Legacy",
                payloadSchemaVersion = 2,
                payload = "{}"
            )
        )
        val legacyWaiting = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.initialized(5UL),
            cache = VaultCacheReadResult.Missing,
            legacySnapshot = legacyPresent
        )

        val migrate = LegacyMigrationConfirmationPolicy.plan(legacyWaiting, addressA, 5UL)
        assertEquals(LegacyMigrationConfirmationPlan.MigrateNow(5UL), migrate)
        assertEquals(
            true,
            LegacyMigrationConfirmationPolicy.confirmationFlag(migrate)
        )
        val missingPayload = LegacyMigrationConfirmationPolicy.plan(legacyWaiting, addressA, null)
        assertTrue(missingPayload is LegacyMigrationConfirmationPlan.Reject)
        assertEquals(
            false,
            LegacyMigrationConfirmationPolicy.confirmationFlag(missingPayload)
        )

        val offline = LegacyMigrationConfirmationPolicy.plan(
            legacyWaiting.copy(keyboard = KeyboardSyncState.Disconnected),
            addressA,
            null
        )
        assertEquals(LegacyMigrationConfirmationPlan.ConfirmAndAwaitSync, offline)
        assertEquals(
            true,
            LegacyMigrationConfirmationPolicy.confirmationFlag(offline)
        )

        // Confirm first: refresh can then act on the confirmed state.
        val confirmed = PasswordVaultSyncStateReducer.onLegacyMigrationConfirmed(legacyWaiting)
        assertEquals(PasswordVaultSyncDecision.InitializeCacheAndRetireLegacy, confirmed.decision)

        // Refresh first: a queued confirmation converges to a success/no-op
        // instead of reporting a false cache-changed error.
        val migrated = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.initialized(5UL),
            cache = loaded(entry(revision = 5UL)),
            legacySnapshot = LegacySnapshotReadResult.Missing
        )
        val alreadyMigrated = LegacyMigrationConfirmationPolicy.plan(migrated, addressA, 5UL)
        assertEquals(LegacyMigrationConfirmationPlan.AlreadyMigrated, alreadyMigrated)
        assertFalse(alreadyMigrated is LegacyMigrationConfirmationPlan.Reject)
        assertEquals(
            false,
            LegacyMigrationConfirmationPolicy.confirmationFlag(alreadyMigrated)
        )

        // Refresh wrote the cache but legacy deletion is still pending.
        val retirementPending = migrated.copy(legacySnapshot = legacyPresent)
        val retry = LegacyMigrationConfirmationPolicy.plan(retirementPending, addressA, 5UL)
        assertEquals(LegacyMigrationConfirmationPlan.RetryLegacyRetirement, retry)
        assertEquals(
            true,
            LegacyMigrationConfirmationPolicy.confirmationFlag(retry)
        )

        // Null/mismatched targets never write a confirmation residue.
        val invalidNull = LegacyMigrationConfirmationPolicy.plan(legacyWaiting, null, 5UL)
        assertEquals(LegacyMigrationConfirmationPlan.InvalidTarget, invalidNull)
        assertNull(LegacyMigrationConfirmationPolicy.confirmationFlag(invalidNull))
        val invalidMismatch = LegacyMigrationConfirmationPolicy.plan(
            legacyWaiting,
            addressB,
            5UL
        )
        assertEquals(LegacyMigrationConfirmationPlan.InvalidTarget, invalidMismatch)
        assertNull(LegacyMigrationConfirmationPolicy.confirmationFlag(invalidMismatch))
        assertFalse(legacyWaiting.legacyMigrationConfirmed)

        // A genuine unreadable cache still rejects and clears confirmation.
        val corrupt = LegacyMigrationConfirmationPolicy.plan(
            legacyWaiting.copy(cache = VaultCacheReadResult.Corrupt("bad")),
            addressA,
            5UL
        )
        assertTrue(corrupt is LegacyMigrationConfirmationPlan.Reject)
        assertEquals(
            false,
            LegacyMigrationConfirmationPolicy.confirmationFlag(corrupt)
        )
    }

    @Test
    fun newerKeyboardReplacesLocalCacheAndDoesNotPushOldLocal() {
        for (pending in listOf(false, true)) {
            val decision = PasswordVaultSyncEngine.evaluate(
                input(
                    KeyboardSyncState.initialized(7UL),
                    loaded(entry(revision = 5UL, pending = pending))
                )
            )
            assertEquals(
                "pending=$pending",
                PasswordVaultSyncDecision.ReplaceCacheFromKeyboard(7UL),
                decision
            )
        }
        val current = input(
            KeyboardSyncState.initialized(7UL),
            loaded(entry(revision = 5UL, pending = true))
        )
        assertTrue(
            PasswordVaultSyncResolver.useKeyboardVersion(current) is VaultSyncResolution.Rejected
        )
        assertEquals(
            ImportGateReason.VERSION_MISMATCH,
            ImportGate.evaluate(gateInput(keyboardRevision = 7UL, cache = loaded(entry(revision = 5UL)))).reason
        )
    }

    @Test
    fun equalRevisionCleanSyncedAndPendingConflictRequiresExplicitChoice() {
        val cleanInput = input(
            KeyboardSyncState.initialized(5UL),
            loaded(entry(revision = 5UL, pending = false))
        )
        assertEquals(PasswordVaultSyncDecision.CleanSynced(5UL), PasswordVaultSyncEngine.evaluate(cleanInput))
        assertTrue(ImportGate.evaluate(gateInput()).allowed)
        assertEquals(ImportGateReason.ALLOWED, ImportGate.evaluate(gateInput()).reason)

        val pendingInput = input(
            KeyboardSyncState.initialized(5UL),
            loaded(entry(revision = 5UL, pending = true))
        )
        assertEquals(
            PasswordVaultSyncDecision.ConflictEqualPending(5UL),
            PasswordVaultSyncEngine.evaluate(pendingInput)
        )
        // Negative control: equal pending conflict is never auto-resolved.
        assertEquals(
            PasswordVaultSyncDecision.ConflictEqualPending(5UL),
            PasswordVaultSyncEngine.evaluate(pendingInput)
        )
        assertFalse(ImportGate.evaluate(gateInput(
            cache = loaded(entry(revision = 5UL, pending = true))
        )).allowed)
        assertEquals(
            ImportGateReason.PENDING_LOCAL_CHANGES,
            ImportGate.evaluate(gateInput(
                cache = loaded(entry(revision = 5UL, pending = true))
            )).reason
        )
        // Restore requires local revision > keyboard; equal revision cannot be pushed.
        val restore = PasswordVaultSyncResolver.restoreKeyboardFromLocal(
            pendingInput,
            explicitConfirmation = true
        )
        assertTrue(restore is VaultSyncResolution.Rejected)
        // Explicit keyboard version adoption replaces local and clears pending.
        val useKeyboard = PasswordVaultSyncResolver.useKeyboardVersion(pendingInput)
        assertEquals(
            VaultSyncResolution.ReplaceLocalWithKeyboard(5UL, retireLegacySnapshot = false),
            useKeyboard
        )
        val resolvedEntry = entry(revision = 5UL, pending = false)
        assertEquals(
            PasswordVaultSyncDecision.CleanSynced(5UL),
            PasswordVaultSyncEngine.evaluate(input(
                KeyboardSyncState.initialized(5UL),
                loaded(resolvedEntry)
            ))
        )
    }

    @Test
    fun localNewerConflictRequiresExplicitChoiceAndNeverPushesAutomatically() {
        val cacheEntry = entry(revision = 5UL, pending = true)
        val conflict = input(
            KeyboardSyncState.initialized(3UL),
            loaded(cacheEntry)
        )
        val decision = PasswordVaultSyncEngine.evaluate(conflict)
        assertEquals(
            PasswordVaultSyncDecision.ConflictLocalNewer(3UL, 5UL),
            decision
        )
        assertFalse(ImportGate.evaluate(gateInput(
            keyboardRevision = 3UL,
            cache = loaded(cacheEntry)
        )).allowed)
        assertEquals(
            ImportGateReason.CONFLICT,
            ImportGate.evaluate(gateInput(
                keyboardRevision = 3UL,
                cache = loaded(entry(revision = 5UL, pending = false))
            )).reason
        )
        assertEquals(
            ImportGateReason.PENDING_LOCAL_CHANGES,
            ImportGate.evaluate(gateInput(
                keyboardRevision = 3UL,
                cache = loaded(cacheEntry)
            )).reason
        )

        // Restore requires explicit confirmation and returns a request only.
        assertTrue(
            PasswordVaultSyncResolver.restoreKeyboardFromLocal(
                conflict,
                explicitConfirmation = false
            ) is VaultSyncResolution.Rejected
        )
        val restore = PasswordVaultSyncResolver.restoreKeyboardFromLocal(
            conflict,
            explicitConfirmation = true
        )
        assertEquals(
            VaultSyncResolution.RestoreKeyboardFromLocal(cacheEntry, keyboardRevision = 3UL),
            restore
        )
        // Negative control: no automatic push or cache mutation occurred.
        assertEquals(
            PasswordVaultSyncDecision.ConflictLocalNewer(3UL, 5UL),
            PasswordVaultSyncEngine.evaluate(conflict)
        )
        assertEquals(cacheEntry, conflict.cache.let { (it as VaultCacheReadResult.Loaded).entry })

        // Choice 1: use keyboard version -> A=K, pending=false.
        val keyboardWins = PasswordVaultSyncResolver.useKeyboardVersion(conflict)
        assertEquals(
            VaultSyncResolution.ReplaceLocalWithKeyboard(3UL, retireLegacySnapshot = false),
            keyboardWins
        )
        val resignedEntry = entry(revision = 3UL, pending = false)
        assertEquals(
            PasswordVaultSyncDecision.CleanSynced(3UL),
            PasswordVaultSyncEngine.evaluate(
                input(KeyboardSyncState.initialized(3UL), loaded(resignedEntry))
            )
        )
    }

    @Test
    fun emptyKeyboardVaultPromptsRestoreLocalAndLegacyInitializedKZero() {
        assertEquals(
            PasswordVaultSyncDecision.NoVaultNoCache,
            PasswordVaultSyncEngine.evaluate(input(KeyboardSyncState.noVault()))
        )
        assertEquals(
            ImportGateReason.KEYBOARD_NO_VAULT,
            ImportGate.evaluate(gateInput(hasVault = false, keyboardRevision = 0UL)).reason
        )

        val cacheEntry = entry(revision = 2UL, pending = false)
        val prompt = input(KeyboardSyncState.noVault(), loaded(cacheEntry))
        assertEquals(
            PasswordVaultSyncDecision.PromptRestoreLocal,
            PasswordVaultSyncEngine.evaluate(prompt)
        )
        assertTrue(
            PasswordVaultSyncResolver.restoreKeyboardFromLocal(prompt, false)
                is VaultSyncResolution.Rejected
        )
        assertEquals(
            VaultSyncResolution.RestoreKeyboardFromLocal(cacheEntry, keyboardRevision = null),
            PasswordVaultSyncResolver.restoreKeyboardFromLocal(prompt, true)
        )
        // Local cache is untouched by the prompt.
        assertEquals(cacheEntry, (prompt.cache as VaultCacheReadResult.Loaded).entry)

        // Firmware rejects requested revision 0 as not newer; do not offer restore for A==0.
        val zeroEntry = entry(revision = 0UL, pending = false)
        val zeroPrompt = input(KeyboardSyncState.noVault(), loaded(zeroEntry))
        assertEquals(
            PasswordVaultSyncDecision.PromptRestoreLocal,
            PasswordVaultSyncEngine.evaluate(zeroPrompt)
        )
        val zeroRestore = PasswordVaultSyncResolver.restoreKeyboardFromLocal(
            zeroPrompt,
            explicitConfirmation = true
        )
        assertTrue(zeroRestore is VaultSyncResolution.Rejected)
        assertTrue((zeroRestore as VaultSyncResolution.Rejected).reason.contains("greater than 0"))
        assertEquals(
            ImportGateReason.KEYBOARD_NO_VAULT,
            ImportGate.evaluate(gateInput(hasVault = false, keyboardRevision = 0UL)).reason
        )

        // Legacy initialized keyboard with K=0 behaves as K<A when A>0.
        assertEquals(
            PasswordVaultSyncDecision.ConflictLocalNewer(0UL, 2UL),
            PasswordVaultSyncEngine.evaluate(
                input(KeyboardSyncState.initialized(0UL), loaded(cacheEntry))
            )
        )
        assertEquals(
            PasswordVaultSyncDecision.CleanSynced(0UL),
            PasswordVaultSyncEngine.evaluate(
                input(
                    KeyboardSyncState.initialized(0UL),
                    loaded(entry(revision = 0UL, pending = false))
                )
            )
        )
        assertEquals(
            PasswordVaultSyncDecision.ConflictEqualPending(0UL),
            PasswordVaultSyncEngine.evaluate(
                input(
                    KeyboardSyncState.initialized(0UL),
                    loaded(entry(revision = 0UL, pending = true))
                )
            )
        )
        // No-vault with legacy/corrupt cache entries does not auto-overwrite them.
        assertEquals(
            PasswordVaultSyncDecision.LegacyCacheRequiresChoice,
            PasswordVaultSyncEngine.evaluate(
                input(KeyboardSyncState.noVault(), VaultCacheReadResult.Legacy("old"))
            )
        )
        assertEquals(
            PasswordVaultSyncDecision.CorruptCache,
            PasswordVaultSyncEngine.evaluate(
                input(KeyboardSyncState.noVault(), VaultCacheReadResult.Corrupt("bad"))
            )
        )
    }

    @Test
    fun legacyAndCorruptCacheRequireExplicitChoice() {
        for ((cache, expected) in listOf(
            VaultCacheReadResult.Legacy("old") to PasswordVaultSyncDecision.LegacyCacheRequiresChoice,
            VaultCacheReadResult.Corrupt("bad") to PasswordVaultSyncDecision.CorruptCache
        )) {
            val state = input(KeyboardSyncState.initialized(8UL), cache)
            assertEquals(expected, PasswordVaultSyncEngine.evaluate(state))
            val resolution = PasswordVaultSyncResolver.useKeyboardVersion(state)
            assertEquals(
                VaultSyncResolution.ReplaceLocalWithKeyboard(8UL, retireLegacySnapshot = false),
                resolution
            )
            val gate = PasswordVaultSyncSnapshot(
                address = addressA,
                keyboard = KeyboardSyncState.initialized(8UL),
                cache = cache
            ).importGate
            assertFalse(gate.allowed)
            val expectedGate = if (cache is VaultCacheReadResult.Legacy) {
                ImportGateReason.CACHE_LEGACY
            } else {
                ImportGateReason.CACHE_CORRUPT
            }
            assertEquals(expectedGate, gate.reason)
        }
    }

    @Test
    fun importGateReasonsCoverEveryBlockedState() {
        assertTrue(ImportGate.evaluate(gateInput()).allowed)
        assertEquals(ImportGateReason.ALLOWED, ImportGate.evaluate(gateInput()).reason)

        val cases = listOf(
            gateInput(connected = false) to ImportGateReason.DISCONNECTED,
            gateInput(loading = true) to ImportGateReason.BUSY,
            gateInput(busy = true) to ImportGateReason.BUSY,
            gateInput(readSucceeded = false) to ImportGateReason.NOT_SYNCED,
            gateInput(hasVault = false) to ImportGateReason.KEYBOARD_NO_VAULT,
            gateInput(revisionSupported = false) to ImportGateReason.UNSUPPORTED_FIRMWARE,
            gateInput(keyboardRevision = null) to ImportGateReason.NOT_SYNCED,
            gateInput(cache = VaultCacheReadResult.Missing) to ImportGateReason.CACHE_MISSING,
            gateInput(cache = VaultCacheReadResult.Legacy("old")) to ImportGateReason.CACHE_LEGACY,
            gateInput(cache = VaultCacheReadResult.Corrupt("bad")) to ImportGateReason.CACHE_CORRUPT,
            gateInput(cache = loaded(entry(address = addressB))) to
                ImportGateReason.CACHE_ADDRESS_MISMATCH,
            gateInput(cache = loaded(entry()), expectedAddress = null) to
                ImportGateReason.CACHE_ADDRESS_MISMATCH,
            gateInput(cache = loaded(entry(revision = 5UL, pending = true))) to
                ImportGateReason.PENDING_LOCAL_CHANGES,
            gateInput(cache = loaded(entry(revision = 4UL))) to ImportGateReason.VERSION_MISMATCH,
            gateInput(cache = loaded(entry(revision = 6UL))) to ImportGateReason.CONFLICT
        )
        for ((input, expected) in cases) {
            val result = ImportGate.evaluate(input)
            assertFalse("expected blocked: $expected", result.allowed)
            assertEquals(expected, result.reason)
        }

        val snapshot = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.initialized(5UL),
            cache = loaded(entry(revision = 5UL, pending = false))
        )
        assertTrue(snapshot.importGate.allowed)
        assertEquals(
            ImportGateReason.BUSY,
            snapshot.copy(busy = true).importGate.reason
        )
        assertEquals(
            ImportGateReason.PENDING_LOCAL_CHANGES,
            snapshot.copy(cache = loaded(entry(revision = 5UL, pending = true))).importGate.reason
        )
        assertEquals(
            ImportGateReason.CONFLICT,
            snapshot.copy(cache = loaded(entry(revision = 6UL))).importGate.reason
        )
        assertEquals(
            ImportGateReason.CACHE_ADDRESS_MISMATCH,
            snapshot.copy(cache = loaded(entry(address = addressB))).importGate.reason
        )
        assertEquals(
            ImportGateReason.CACHE_ADDRESS_MISMATCH,
            snapshot.copy(address = null).importGate.reason
        )
        // Direct gate check with cache address B vs expected address A.
        assertFalse(
            ImportGate.evaluate(gateInput(cache = loaded(entry(address = addressB)))).allowed
        )
        assertEquals(
            ImportGateReason.CACHE_ADDRESS_MISMATCH,
            ImportGate.evaluate(
                gateInput(cache = loaded(entry(address = addressB)))
            ).reason
        )
    }

    @Test
    fun exportGateAllowsOfflineAndPendingButBlocksUnsupportedAndNoCache() {
        val loadedPending = VaultCacheReadResult.Loaded(entry(revision = 5UL, pending = true))
        val allowed = PasswordVaultExportGate.evaluate(
            ExportGateInput(loadedPending, firmwareUnsupported = false)
        )
        assertEquals(ExportGateResult(true, ExportGateReason.ALLOWED), allowed)
        assertTrue(PasswordVaultExportGate.unavailableMessage(allowed.reason).isNotBlank())

        val cases = listOf(
            ExportGateInput(VaultCacheReadResult.Missing, false) to ExportGateReason.NO_CACHE,
            ExportGateInput(VaultCacheReadResult.Legacy("old"), false) to ExportGateReason.CACHE_UNREADABLE,
            ExportGateInput(VaultCacheReadResult.Corrupt("bad"), false) to ExportGateReason.CACHE_UNREADABLE,
            ExportGateInput(loadedPending, true) to ExportGateReason.UNSUPPORTED_FIRMWARE,
            ExportGateInput(loadedPending, false, busy = true) to ExportGateReason.BUSY,
            ExportGateInput(loadedPending, false, exporting = true) to ExportGateReason.EXPORTING
        )
        for ((input, expected) in cases) {
            val result = PasswordVaultExportGate.evaluate(input)
            assertFalse(result.allowed)
            assertEquals(expected, result.reason)
            assertTrue(PasswordVaultExportGate.unavailableMessage(result.reason).isNotBlank())
        }
        val missingMessage = PasswordVaultExportGate.unavailableMessage(ExportGateReason.NO_CACHE)
        val unsupportedMessage = PasswordVaultExportGate.unavailableMessage(
            ExportGateReason.UNSUPPORTED_FIRMWARE
        )
        assertTrue(missingMessage.contains("No local cache"))
        assertTrue(unsupportedMessage.contains("Firmware update required"))

        val offline = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.Disconnected,
            cache = loadedPending
        )
        assertTrue(offline.exportGate.allowed)
        assertEquals(ExportGateReason.ALLOWED, offline.exportGate.reason)

        val unsupported = offline.copy(keyboard = KeyboardSyncState.FirmwareUnsupported)
        assertFalse(unsupported.exportGate.allowed)
        assertEquals(ExportGateReason.UNSUPPORTED_FIRMWARE, unsupported.exportGate.reason)
    }

    @Test
    fun formatterAndReducersCoverStatusPendingConflictsAndLegacyPrompt() {
        val cleanSnapshot = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.initialized(5UL),
            cache = loaded(entry(revision = 5UL))
        )
        val cleanUi = PasswordVaultSyncStatusFormatter.format(cleanSnapshot)
        assertTrue(cleanUi.title.contains("version 5"))
        assertTrue(cleanUi.title.contains("synced"))
        assertFalse(cleanUi.isError)
        assertFalse(cleanUi.detail?.contains("Local changes pending sync") == true)

        val equalPending = cleanSnapshot.copy(
            cache = loaded(entry(revision = 5UL, pending = true))
        )
        val equalUi = PasswordVaultSyncStatusFormatter.format(equalPending)
        assertTrue(equalUi.isError)
        assertTrue(equalUi.detail!!.contains("Local changes pending sync"))
        assertTrue(equalUi.showUseKeyboardVersion)
        assertTrue(equalUi.showRestoreFromLocal)
        assertFalse(equalUi.restoreEnabled)
        assertTrue(equalUi.restoreExplanation!!.contains("newer"))

        val localNewer = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.initialized(3UL),
            cache = loaded(entry(revision = 5UL, pending = true))
        )
        val localUi = PasswordVaultSyncStatusFormatter.format(localNewer)
        assertTrue(localUi.title.contains("version 5"))
        assertTrue(localUi.title.contains("keyboard version 3"))
        assertTrue(localUi.detail!!.contains("Local changes pending sync"))
        assertTrue(localUi.showUseKeyboardVersion)
        assertTrue(localUi.showRestoreFromLocal)
        assertFalse(localUi.restoreEnabled)
        assertTrue(localUi.restoreExplanation!!.contains("not available"))
        val withPort = localNewer.copy(restorePortAvailable = true)
        assertTrue(PasswordVaultSyncStatusFormatter.format(withPort).restoreEnabled)

        val unsupportedWithCache = localNewer.copy(
            keyboard = KeyboardSyncState.revisionUnsupported()
        )
        val unsupportedUi = PasswordVaultSyncStatusFormatter.format(unsupportedWithCache)
        assertTrue(unsupportedUi.isError)
        assertTrue(unsupportedUi.title.contains("Firmware update required"))
        assertTrue(unsupportedUi.detail!!.contains("version 5"))
        assertTrue(unsupportedUi.detail!!.contains("kept"))

        val legacyPresent = LegacySnapshotReadResult.Present(
            LegacySnapshotPreview(
                recordCount = 3,
                exportedAt = "2026-12-26T13:14:15Z",
                deviceName = "Legacy KB",
                savedAt = "2026-12-26T13:14:15Z"
            ),
            LocalVaultBackup(
                localSnapshotSchema = 1,
                savedAt = "2026-12-26T13:14:15Z",
                recordCount = 3,
                deviceName = "Legacy KB",
                payloadSchemaVersion = 2,
                payload = "{}"
            )
        )
        val legacySnapshot = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.initialized(5UL),
            cache = VaultCacheReadResult.Missing,
            legacySnapshot = legacyPresent
        )
        val legacyUi = PasswordVaultSyncStatusFormatter.format(legacySnapshot)
        assertTrue(legacyUi.title.contains("Legacy snapshot"))
        assertTrue(legacyUi.detail!!.contains("3 records"))
        assertTrue(legacyUi.detail!!.contains("Legacy KB"))
        assertTrue(legacyUi.detail!!.contains("2026-12-26T13:14:15Z"))
        assertTrue(legacyUi.showConfirmLegacyMigration)
        assertTrue(legacyUi.showCancelLegacyMigration)

        val confirmed = PasswordVaultSyncStateReducer.onLegacyMigrationConfirmed(legacySnapshot)
        assertTrue(PasswordVaultSyncStatusFormatter.format(confirmed).title.contains("Migrating"))
        val cancelled = PasswordVaultSyncStateReducer.onLegacyMigrationCancelled(confirmed)
        assertEquals(legacySnapshot.decision, cancelled.decision)
        assertTrue(PasswordVaultSyncStatusFormatter.format(cancelled).showConfirmLegacyMigration)

        val confirmedOffline = legacySnapshot.copy(
            keyboard = KeyboardSyncState.Disconnected,
            legacyMigrationConfirmed = true
        )
        val confirmedOfflineUi = PasswordVaultSyncStatusFormatter.format(confirmedOffline)
        assertTrue(confirmedOfflineUi.title.contains("confirmed"))
        assertTrue(confirmedOfflineUi.showCancelLegacyMigration)

        val pendingRetirement = cleanSnapshot.copy(
            cache = loaded(entry(revision = 5UL)),
            legacySnapshot = legacyPresent,
            legacyMigrationConfirmed = true
        )
        val pendingUi = PasswordVaultSyncStatusFormatter.format(pendingRetirement)
        assertEquals(PasswordVaultSyncDecision.CleanSynced(5UL), pendingRetirement.decision)
        assertTrue(pendingUi.detail!!.contains("Legacy snapshot could not be removed"))
        assertTrue(pendingUi.showConfirmLegacyMigration)

        for (cache in listOf(
            VaultCacheReadResult.Corrupt("bad"),
            VaultCacheReadResult.Legacy("old")
        )) {
            val noVaultState = PasswordVaultSyncSnapshot(
                address = addressA,
                keyboard = KeyboardSyncState.noVault(),
                cache = cache
            )
            val noVaultUi = PasswordVaultSyncStatusFormatter.format(noVaultState)
            if (cache is VaultCacheReadResult.Corrupt) assertTrue(noVaultUi.isError)
            assertFalse(noVaultUi.showUseKeyboardVersion)
            assertTrue(noVaultUi.detail!!.contains("Set up or update the vault on the keyboard"))
            val rejected = PasswordVaultSyncResolver.useKeyboardVersion(noVaultState.engineInput)
            assertTrue(rejected is VaultSyncResolution.Rejected)
            assertTrue((rejected as VaultSyncResolution.Rejected).reason.contains("no password vault"))
        }

        val promptRestore = PasswordVaultSyncSnapshot(
            address = addressA,
            keyboard = KeyboardSyncState.noVault(),
            cache = loaded(entry(revision = 4UL, pending = false))
        )
        val promptUi = PasswordVaultSyncStatusFormatter.format(promptRestore)
        assertTrue(promptUi.title.contains("version 4"))
        assertTrue(promptUi.detail!!.contains("kept unchanged"))
        assertTrue(promptUi.detail!!.contains("no automatic restore"))
        assertTrue(promptUi.showRestoreFromLocal)
        assertFalse(promptUi.restoreEnabled)

        val offline = localNewer.copy(
            keyboard = KeyboardSyncState.Disconnected,
            cache = loaded(entry(revision = 5UL, pending = true))
        )
        val offlineUi = PasswordVaultSyncStatusFormatter.format(offline)
        assertTrue(offlineUi.title.contains("version 5"))
        assertTrue(offlineUi.detail!!.contains("Local changes pending sync"))
        assertFalse(offlineUi.isError)

        // Target switching clears address-specific cache and legacy confirmation.
        val targetChanged = PasswordVaultSyncStateReducer.onTargetChanged(
            localNewer.copy(legacyMigrationConfirmed = true),
            addressB.lowercase()
        )
        assertEquals(addressB, targetChanged.address)
        assertEquals(KeyboardSyncState.Disconnected, targetChanged.keyboard)
        assertEquals(VaultCacheReadResult.Missing, targetChanged.cache)
        assertEquals(LegacySnapshotReadResult.Missing, targetChanged.legacySnapshot)
        assertFalse(targetChanged.legacyMigrationConfirmed)
        assertTrue(targetChanged.loading)

        // Disconnect keeps the cache available for offline export.
        val disconnected = PasswordVaultSyncStateReducer.onDisconnected(localNewer)
        assertEquals(KeyboardSyncState.Disconnected, disconnected.keyboard)
        assertEquals(localNewer.cache, disconnected.cache)
        assertTrue(disconnected.exportGate.allowed)
        assertFalse(disconnected.importGate.allowed)

        val loadedState = PasswordVaultSyncStateReducer.onKeyboardSynced(
            current = cleanSnapshot.copy(loading = true),
            keyboard = KeyboardSyncState.initialized(5UL),
            cache = loaded(entry(revision = 5UL)),
            legacySnapshot = LegacySnapshotReadResult.Missing,
            address = addressA.lowercase()
        )
        assertEquals(cleanSnapshot.decision, loadedState.decision)
        assertFalse(loadedState.loading)
        assertEquals(cleanSnapshot.address, loadedState.address)

        val notSynced = PasswordVaultSyncStateReducer.onNotSynced(cleanSnapshot)
        assertEquals(KeyboardSyncState.NotSynced, notSynced.keyboard)
        val busy = PasswordVaultSyncStateReducer.onBusy(cleanSnapshot, true)
        assertTrue(busy.busy)
        assertEquals(ImportGateReason.BUSY, busy.importGate.reason)
        assertEquals(ExportGateReason.BUSY, busy.exportGate.reason)
        val loading = PasswordVaultSyncStateReducer.onLoading(cleanSnapshot)
        assertTrue(loading.loading)
        assertEquals(ImportGateReason.BUSY, loading.importGate.reason)
        assertEquals(ExportGateReason.BUSY, loading.exportGate.reason)
        val exporting = PasswordVaultSyncStateReducer.onExporting(cleanSnapshot, true)
        assertTrue(exporting.exporting)
    }
}
