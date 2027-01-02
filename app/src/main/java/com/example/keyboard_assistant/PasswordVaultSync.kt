// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

/** Keyboard-side state needed by the pure sync matrix and import gate. */
sealed interface KeyboardSyncState {
    companion object {
        fun noVault(): Synced = Synced.noVault()
        fun initialized(revision: ULong): Synced = Synced.initialized(revision)
        fun revisionUnsupported(): Synced = Synced.revisionUnsupported()
    }

    data object Disconnected : KeyboardSyncState
    data object NotSynced : KeyboardSyncState
    data object FirmwareUnsupported : KeyboardSyncState

    data class Synced(
        val hasVault: Boolean,
        val revisionSupported: Boolean,
        val revision: ULong?
    ) : KeyboardSyncState {
        companion object {
            fun noVault(): Synced = Synced(
                hasVault = false,
                revisionSupported = true,
                revision = 0UL
            )

            fun initialized(revision: ULong): Synced = Synced(
                hasVault = true,
                revisionSupported = true,
                revision = revision
            )

            fun revisionUnsupported(): Synced = Synced(
                hasVault = true,
                revisionSupported = false,
                revision = null
            )
        }
    }
}

sealed interface SyncLegacySnapshotState {
    data object Absent : SyncLegacySnapshotState
    data class Present(val confirmed: Boolean = false) : SyncLegacySnapshotState
}

/** Maps keyboard revision read outcomes to the pure sync matrix state. */
object KeyboardSyncStateMapper {
    fun fromRevisionResult(result: VaultRevisionResult): KeyboardSyncState {
        return when (result) {
            is VaultRevisionResult.Supported ->
                KeyboardSyncState.initialized(result.revision)
            VaultRevisionResult.Unsupported ->
                KeyboardSyncState.revisionUnsupported()
            is VaultRevisionResult.Error -> KeyboardSyncState.NotSynced
            is VaultRevisionResult.Cancelled -> KeyboardSyncState.NotSynced
        }
    }
}

data class PasswordVaultSyncInput(
    val keyboard: KeyboardSyncState,
    val cache: VaultCacheReadResult,
    val legacySnapshot: SyncLegacySnapshotState = SyncLegacySnapshotState.Absent
)

sealed interface PasswordVaultSyncDecision {
    data object Disconnected : PasswordVaultSyncDecision
    data object NotSynced : PasswordVaultSyncDecision
    data object UnsupportedFirmware : PasswordVaultSyncDecision
    data object NoVaultNoCache : PasswordVaultSyncDecision
    data object CorruptCache : PasswordVaultSyncDecision
    data object LegacyCacheRequiresChoice : PasswordVaultSyncDecision
    data object LegacySnapshotConfirmationRequired : PasswordVaultSyncDecision
    data object InitializeCacheFromKeyboard : PasswordVaultSyncDecision
    data object InitializeCacheAndRetireLegacy : PasswordVaultSyncDecision
    data class ReplaceCacheFromKeyboard(val keyboardRevision: ULong) : PasswordVaultSyncDecision
    data class CleanSynced(val revision: ULong) : PasswordVaultSyncDecision
    data class ConflictEqualPending(val revision: ULong) : PasswordVaultSyncDecision
    data class ConflictLocalNewer(
        val keyboardRevision: ULong,
        val localRevision: ULong
    ) : PasswordVaultSyncDecision
    data object PromptRestoreLocal : PasswordVaultSyncDecision
}

/**
 * Pure direction matrix. Never auto-pushes local changes to the keyboard and
 * never silently overwrites either side; revision values are compared as
 * unsigned 64-bit values only (never timestamps or file metadata).
 */
object PasswordVaultSyncEngine {
    fun evaluate(input: PasswordVaultSyncInput): PasswordVaultSyncDecision {
        return when (val keyboard = input.keyboard) {
            KeyboardSyncState.Disconnected -> PasswordVaultSyncDecision.Disconnected
            KeyboardSyncState.NotSynced -> PasswordVaultSyncDecision.NotSynced
            KeyboardSyncState.FirmwareUnsupported -> PasswordVaultSyncDecision.UnsupportedFirmware
            is KeyboardSyncState.Synced -> evaluateSynced(keyboard, input)
        }
    }

    private fun evaluateSynced(
        keyboard: KeyboardSyncState.Synced,
        input: PasswordVaultSyncInput
    ): PasswordVaultSyncDecision {
        if (!keyboard.hasVault) {
            return when (input.cache) {
                VaultCacheReadResult.Missing -> PasswordVaultSyncDecision.NoVaultNoCache
                is VaultCacheReadResult.Loaded -> PasswordVaultSyncDecision.PromptRestoreLocal
                is VaultCacheReadResult.Legacy -> PasswordVaultSyncDecision.LegacyCacheRequiresChoice
                is VaultCacheReadResult.Corrupt -> PasswordVaultSyncDecision.CorruptCache
            }
        }
        if (!keyboard.revisionSupported || keyboard.revision == null) {
            return PasswordVaultSyncDecision.UnsupportedFirmware
        }
        val keyboardRevision = keyboard.revision
        return when (val cache = input.cache) {
            is VaultCacheReadResult.Corrupt -> PasswordVaultSyncDecision.CorruptCache
            is VaultCacheReadResult.Legacy -> PasswordVaultSyncDecision.LegacyCacheRequiresChoice
            VaultCacheReadResult.Missing -> when (val legacy = input.legacySnapshot) {
                SyncLegacySnapshotState.Absent ->
                    PasswordVaultSyncDecision.InitializeCacheFromKeyboard
                is SyncLegacySnapshotState.Present ->
                    if (legacy.confirmed) {
                        PasswordVaultSyncDecision.InitializeCacheAndRetireLegacy
                    } else {
                        PasswordVaultSyncDecision.LegacySnapshotConfirmationRequired
                    }
            }
            is VaultCacheReadResult.Loaded -> {
                val localRevision = cache.entry.localRevision
                when {
                    keyboardRevision > localRevision ->
                        PasswordVaultSyncDecision.ReplaceCacheFromKeyboard(keyboardRevision)
                    keyboardRevision < localRevision ->
                        PasswordVaultSyncDecision.ConflictLocalNewer(
                            keyboardRevision = keyboardRevision,
                            localRevision = localRevision
                        )
                    cache.entry.localChangePending ->
                        PasswordVaultSyncDecision.ConflictEqualPending(keyboardRevision)
                    else -> PasswordVaultSyncDecision.CleanSynced(keyboardRevision)
                }
            }
        }
    }
}

sealed interface VaultSyncResolution {
    data class ReplaceLocalWithKeyboard(
        val keyboardRevision: ULong,
        val retireLegacySnapshot: Boolean = false
    ) : VaultSyncResolution

    data class RestoreKeyboardFromLocal(
        val entry: VaultCacheEntry,
        val keyboardRevision: ULong?
    ) : VaultSyncResolution

    data class Rejected(val reason: String) : VaultSyncResolution
}

/**
 * Explicit user choices. These helpers never perform I/O or claim success;
 * restore writeback is deliberately only a request for a downstream port.
 */
object PasswordVaultSyncResolver {
    fun useKeyboardVersion(input: PasswordVaultSyncInput): VaultSyncResolution {
        val decision = PasswordVaultSyncEngine.evaluate(input)
        val synced = input.keyboard as? KeyboardSyncState.Synced
            ?: return VaultSyncResolution.Rejected("Keyboard is not synced")
        if (!synced.hasVault) {
            return VaultSyncResolution.Rejected(
                "Keyboard has no password vault; set up or update the vault on the keyboard, then refresh"
            )
        }
        if (!synced.revisionSupported || synced.revision == null) {
            return VaultSyncResolution.Rejected("Keyboard vault revision is unavailable")
        }
        return when (decision) {
            is PasswordVaultSyncDecision.ConflictEqualPending,
            is PasswordVaultSyncDecision.ConflictLocalNewer,
            PasswordVaultSyncDecision.LegacyCacheRequiresChoice,
            PasswordVaultSyncDecision.CorruptCache ->
                VaultSyncResolution.ReplaceLocalWithKeyboard(synced.revision)
            else -> VaultSyncResolution.Rejected("No local conflict to resolve")
        }
    }

    fun restoreKeyboardFromLocal(
        input: PasswordVaultSyncInput,
        explicitConfirmation: Boolean
    ): VaultSyncResolution {
        val decision = PasswordVaultSyncEngine.evaluate(input)
        val entry = (input.cache as? VaultCacheReadResult.Loaded)?.entry
            ?: return VaultSyncResolution.Rejected("No local cache to restore")
        if (entry.localRevision == 0UL) {
            return VaultSyncResolution.Rejected(
                "Local revision must be greater than 0 to restore the keyboard"
            )
        }
        return when (decision) {
            is PasswordVaultSyncDecision.ConflictLocalNewer -> {
                if (!explicitConfirmation) {
                    VaultSyncResolution.Rejected("Explicit confirmation is required")
                } else if (entry.localRevision <= decision.keyboardRevision) {
                    VaultSyncResolution.Rejected("Local revision must be newer than keyboard")
                } else {
                    VaultSyncResolution.RestoreKeyboardFromLocal(
                        entry = entry,
                        keyboardRevision = decision.keyboardRevision
                    )
                }
            }
            PasswordVaultSyncDecision.PromptRestoreLocal -> {
                if (!explicitConfirmation) {
                    VaultSyncResolution.Rejected("Explicit confirmation is required")
                } else {
                    VaultSyncResolution.RestoreKeyboardFromLocal(
                        entry = entry,
                        keyboardRevision = null
                    )
                }
            }
            else -> VaultSyncResolution.Rejected("No keyboard restore is pending")
        }
    }
}

enum class ImportGateReason {
    ALLOWED,
    DISCONNECTED,
    NOT_SYNCED,
    BUSY,
    UNSUPPORTED_FIRMWARE,
    KEYBOARD_NO_VAULT,
    CACHE_MISSING,
    CACHE_CORRUPT,
    CACHE_LEGACY,
    CACHE_ADDRESS_MISMATCH,
    PENDING_LOCAL_CHANGES,
    VERSION_MISMATCH,
    CONFLICT
}

data class ImportGateResult(
    val allowed: Boolean,
    val reason: ImportGateReason
) {
    companion object {
        fun allowed(): ImportGateResult = ImportGateResult(true, ImportGateReason.ALLOWED)
        fun blocked(reason: ImportGateReason): ImportGateResult =
            ImportGateResult(false, reason)
    }
}

data class ImportGateInput(
    val connected: Boolean,
    val readSucceeded: Boolean,
    val revisionSupported: Boolean,
    val hasVault: Boolean,
    val keyboardRevision: ULong?,
    val cache: VaultCacheReadResult,
    val loading: Boolean = false,
    val busy: Boolean = false,
    val expectedAddress: String? = null
)

/**
 * Pure import predicate: true only when connected, synced read succeeded,
 * revision is supported, a valid cache exists for the current address,
 * A == K, no local change is pending and no conflict is unresolved.
 */
object ImportGate {
    fun evaluate(input: ImportGateInput): ImportGateResult {
        if (!input.connected) return ImportGateResult.blocked(ImportGateReason.DISCONNECTED)
        if (input.loading || input.busy) return ImportGateResult.blocked(ImportGateReason.BUSY)
        if (!input.revisionSupported) {
            return ImportGateResult.blocked(ImportGateReason.UNSUPPORTED_FIRMWARE)
        }
        if (!input.readSucceeded) return ImportGateResult.blocked(ImportGateReason.NOT_SYNCED)
        if (!input.hasVault) return ImportGateResult.blocked(ImportGateReason.KEYBOARD_NO_VAULT)
        val keyboardRevision = input.keyboardRevision
            ?: return ImportGateResult.blocked(ImportGateReason.NOT_SYNCED)
        return when (val cache = input.cache) {
            VaultCacheReadResult.Missing ->
                ImportGateResult.blocked(ImportGateReason.CACHE_MISSING)
            is VaultCacheReadResult.Legacy ->
                ImportGateResult.blocked(ImportGateReason.CACHE_LEGACY)
            is VaultCacheReadResult.Corrupt ->
                ImportGateResult.blocked(ImportGateReason.CACHE_CORRUPT)
            is VaultCacheReadResult.Loaded -> {
                val entry = cache.entry
                val expectedAddress = VaultCacheAddress.normalize(input.expectedAddress)
                when {
                    expectedAddress == null || entry.address != expectedAddress ->
                        ImportGateResult.blocked(ImportGateReason.CACHE_ADDRESS_MISMATCH)
                    entry.localChangePending ->
                        ImportGateResult.blocked(ImportGateReason.PENDING_LOCAL_CHANGES)
                    entry.localRevision < keyboardRevision ->
                        ImportGateResult.blocked(ImportGateReason.VERSION_MISMATCH)
                    entry.localRevision > keyboardRevision ->
                        ImportGateResult.blocked(ImportGateReason.CONFLICT)
                    else -> ImportGateResult.allowed()
                }
            }
        }
    }
}

enum class ExportGateReason {
    ALLOWED,
    NO_CACHE,
    CACHE_UNREADABLE,
    UNSUPPORTED_FIRMWARE,
    BUSY,
    EXPORTING
}

data class ExportGateResult(
    val allowed: Boolean,
    val reason: ExportGateReason
)

data class ExportGateInput(
    val cache: VaultCacheReadResult,
    val firmwareUnsupported: Boolean,
    val busy: Boolean = false,
    val exporting: Boolean = false
)

/**
 * Export availability: v3 cache export is available offline when a valid cache
 * exists, including while local changes are pending, but is blocked when the
 * firmware revision is unsupported or no valid cache exists.
 */
object PasswordVaultExportGate {
    fun unavailableMessage(reason: ExportGateReason): String {
        return when (reason) {
            ExportGateReason.ALLOWED -> "Password backup export is available"
            ExportGateReason.NO_CACHE ->
                "No local cache for this keyboard; refresh while connected to create one."
            ExportGateReason.CACHE_UNREADABLE ->
                "Local cache is unreadable; sync from the keyboard to replace it."
            ExportGateReason.UNSUPPORTED_FIRMWARE ->
                "Firmware update required: vault revision is unsupported, so v3 export is unavailable."
            ExportGateReason.BUSY -> "Password operation in progress"
            ExportGateReason.EXPORTING -> "Password backup export is already in progress"
        }
    }

    fun evaluate(input: ExportGateInput): ExportGateResult {
        if (input.exporting) return ExportGateResult(false, ExportGateReason.EXPORTING)
        if (input.busy) return ExportGateResult(false, ExportGateReason.BUSY)
        if (input.firmwareUnsupported) {
            return ExportGateResult(false, ExportGateReason.UNSUPPORTED_FIRMWARE)
        }
        return when (input.cache) {
            VaultCacheReadResult.Missing ->
                ExportGateResult(false, ExportGateReason.NO_CACHE)
            is VaultCacheReadResult.Legacy,
            is VaultCacheReadResult.Corrupt ->
                ExportGateResult(false, ExportGateReason.CACHE_UNREADABLE)
            is VaultCacheReadResult.Loaded -> ExportGateResult(true, ExportGateReason.ALLOWED)
        }
    }
}

/** Complete ViewModel-facing sync snapshot (pure and immutable). */
data class PasswordVaultSyncSnapshot(
    val address: String? = null,
    val keyboard: KeyboardSyncState = KeyboardSyncState.Disconnected,
    val cache: VaultCacheReadResult = VaultCacheReadResult.Missing,
    val legacySnapshot: LegacySnapshotReadResult = LegacySnapshotReadResult.Missing,
    val legacyMigrationConfirmed: Boolean = false,
    val loading: Boolean = false,
    val busy: Boolean = false,
    val exporting: Boolean = false,
    val restorePortAvailable: Boolean = false,
    val restoreRequiresRefresh: Boolean = false
) {
    val engineInput: PasswordVaultSyncInput
        get() = PasswordVaultSyncInput(
            keyboard = keyboard,
            cache = cache,
            legacySnapshot = when (val legacy = legacySnapshot) {
                is LegacySnapshotReadResult.Present ->
                    SyncLegacySnapshotState.Present(legacyMigrationConfirmed)
                else -> SyncLegacySnapshotState.Absent
            }
        )

    val decision: PasswordVaultSyncDecision
        get() = PasswordVaultSyncEngine.evaluate(engineInput)

    val cacheEntry: VaultCacheEntry?
        get() = (cache as? VaultCacheReadResult.Loaded)?.entry

    val legacyPreview: LegacySnapshotPreview?
        get() = (legacySnapshot as? LegacySnapshotReadResult.Present)?.preview

    val firmwareUnsupported: Boolean
        get() = keyboard == KeyboardSyncState.FirmwareUnsupported ||
            decision == PasswordVaultSyncDecision.UnsupportedFirmware

    val importGate: ImportGateResult
        get() {
            val synced = keyboard as? KeyboardSyncState.Synced
            val unsupportedFirmware = keyboard == KeyboardSyncState.FirmwareUnsupported ||
                (synced != null && synced.hasVault && !synced.revisionSupported)
            return ImportGate.evaluate(
                ImportGateInput(
                    connected = keyboard !is KeyboardSyncState.Disconnected,
                    readSucceeded = synced != null || unsupportedFirmware,
                    revisionSupported = !unsupportedFirmware,
                    hasVault = synced?.hasVault == true,
                    keyboardRevision = synced?.revision,
                    cache = cache,
                    loading = loading,
                    busy = busy,
                    expectedAddress = address
                )
            )
        }

    val exportGate: ExportGateResult
        get() = PasswordVaultExportGate.evaluate(
            ExportGateInput(
                cache = cache,
                firmwareUnsupported = firmwareUnsupported,
                busy = busy || loading,
                exporting = exporting
            )
        )
}

/**
 * Pure decision for an explicit legacy-snapshot migration confirmation after
 * re-reading the serialized current snapshot. It distinguishes an already
 * completed migration (e.g. a queued refresh migrated first) from a genuine
 * cache conflict, so ordering races converge without a false error.
 */
sealed interface LegacyMigrationConfirmationPlan {
    data object InvalidTarget : LegacyMigrationConfirmationPlan
    data object NothingToMigrate : LegacyMigrationConfirmationPlan
    data object AlreadyMigrated : LegacyMigrationConfirmationPlan
    data object RetryLegacyRetirement : LegacyMigrationConfirmationPlan
    data object ConfirmAndAwaitSync : LegacyMigrationConfirmationPlan
    data class MigrateNow(val revision: ULong) : LegacyMigrationConfirmationPlan
    data class Reject(val message: String) : LegacyMigrationConfirmationPlan
}

object LegacyMigrationConfirmationPolicy {
    /**
     * Computes the next confirmation action from the current snapshot and the
     * validated keyboard payload revision for [targetAddress]. The caller runs
     * this only under the shared sync mutex/busy scope.
     */
    fun plan(
        snapshot: PasswordVaultSyncSnapshot,
        targetAddress: String?,
        keyboardPayloadRevision: ULong?
    ): LegacyMigrationConfirmationPlan {
        val target = VaultCacheAddress.normalize(targetAddress)
        val snapshotAddress = VaultCacheAddress.normalize(snapshot.address)
        if (target == null || snapshotAddress != target) {
            return LegacyMigrationConfirmationPlan.InvalidTarget
        }
        if (snapshot.legacySnapshot !is LegacySnapshotReadResult.Present) {
            return if (snapshot.cache is VaultCacheReadResult.Loaded) {
                LegacyMigrationConfirmationPlan.AlreadyMigrated
            } else {
                LegacyMigrationConfirmationPlan.NothingToMigrate
            }
        }
        return when (snapshot.cache) {
            is VaultCacheReadResult.Loaded ->
                LegacyMigrationConfirmationPlan.RetryLegacyRetirement
            VaultCacheReadResult.Missing -> {
                val confirmed = snapshot.copy(legacyMigrationConfirmed = true)
                when (confirmed.decision) {
                    PasswordVaultSyncDecision.Disconnected,
                    PasswordVaultSyncDecision.NotSynced ->
                        LegacyMigrationConfirmationPlan.ConfirmAndAwaitSync
                    PasswordVaultSyncDecision.InitializeCacheAndRetireLegacy -> {
                        val synced = snapshot.keyboard as? KeyboardSyncState.Synced
                        val revision = synced?.revision
                        if (synced == null || !synced.hasVault || !synced.revisionSupported ||
                            revision == null || keyboardPayloadRevision == null ||
                            keyboardPayloadRevision != revision
                        ) {
                            LegacyMigrationConfirmationPlan.Reject(
                                "Refresh the password vault before migrating the legacy snapshot"
                            )
                        } else {
                            LegacyMigrationConfirmationPlan.MigrateNow(revision)
                        }
                    }
                    PasswordVaultSyncDecision.UnsupportedFirmware ->
                        LegacyMigrationConfirmationPlan.Reject(
                            "Firmware update required before migrating the legacy snapshot"
                        )
                    PasswordVaultSyncDecision.NoVaultNoCache ->
                        LegacyMigrationConfirmationPlan.Reject(
                            "The keyboard has no password vault to migrate the legacy snapshot to"
                        )
                    else -> LegacyMigrationConfirmationPlan.Reject(
                        "Refresh the password vault before migrating the legacy snapshot"
                    )
                }
            }
            is VaultCacheReadResult.Legacy,
            is VaultCacheReadResult.Corrupt ->
                LegacyMigrationConfirmationPlan.Reject(
                    "Local cache changed; review before migrating"
                )
        }
    }

    /** Target confirmation flag to persist for [plan]; null means no mutation. */
    fun confirmationFlag(plan: LegacyMigrationConfirmationPlan): Boolean? {
        return when (plan) {
            LegacyMigrationConfirmationPlan.InvalidTarget -> null
            LegacyMigrationConfirmationPlan.NothingToMigrate,
            LegacyMigrationConfirmationPlan.AlreadyMigrated -> false
            LegacyMigrationConfirmationPlan.RetryLegacyRetirement,
            LegacyMigrationConfirmationPlan.ConfirmAndAwaitSync -> true
            is LegacyMigrationConfirmationPlan.MigrateNow -> true
            is LegacyMigrationConfirmationPlan.Reject -> false
        }
    }
}

object PasswordVaultSyncStateReducer {
    fun onTargetChanged(
        current: PasswordVaultSyncSnapshot,
        address: String?
    ): PasswordVaultSyncSnapshot {
        return current.copy(
            address = VaultCacheAddress.normalize(address),
            keyboard = KeyboardSyncState.Disconnected,
            cache = VaultCacheReadResult.Missing,
            legacySnapshot = LegacySnapshotReadResult.Missing,
            legacyMigrationConfirmed = false,
            loading = true,
            busy = false,
            exporting = false,
            restoreRequiresRefresh = false
        )
    }

    fun onLoading(current: PasswordVaultSyncSnapshot): PasswordVaultSyncSnapshot {
        return current.copy(loading = true)
    }

    fun onDisconnected(current: PasswordVaultSyncSnapshot): PasswordVaultSyncSnapshot {
        return current.copy(
            keyboard = KeyboardSyncState.Disconnected,
            loading = false,
            busy = false
        )
    }

    fun onNotSynced(current: PasswordVaultSyncSnapshot): PasswordVaultSyncSnapshot {
        return current.copy(
            keyboard = KeyboardSyncState.NotSynced,
            loading = false,
            busy = false
        )
    }

    fun onKeyboardSynced(
        current: PasswordVaultSyncSnapshot,
        keyboard: KeyboardSyncState,
        cache: VaultCacheReadResult,
        legacySnapshot: LegacySnapshotReadResult,
        address: String?
    ): PasswordVaultSyncSnapshot {
        val normalized = VaultCacheAddress.normalize(address)
        val sameTarget = normalized != null && normalized == current.address
        return current.copy(
            address = normalized ?: current.address,
            keyboard = keyboard,
            cache = cache,
            legacySnapshot = legacySnapshot,
            legacyMigrationConfirmed = if (sameTarget) current.legacyMigrationConfirmed else false,
            loading = false,
            restoreRequiresRefresh = false
        )
    }

    fun onCacheUpdated(
        current: PasswordVaultSyncSnapshot,
        cache: VaultCacheReadResult
    ): PasswordVaultSyncSnapshot {
        return current.copy(cache = cache, loading = false)
    }

    fun onLegacyMigrationConfirmed(
        current: PasswordVaultSyncSnapshot
    ): PasswordVaultSyncSnapshot {
        return current.copy(legacyMigrationConfirmed = true)
    }

    fun onLegacyMigrationCancelled(
        current: PasswordVaultSyncSnapshot
    ): PasswordVaultSyncSnapshot {
        return current.copy(legacyMigrationConfirmed = false)
    }

    fun onBusy(
        current: PasswordVaultSyncSnapshot,
        busy: Boolean
    ): PasswordVaultSyncSnapshot {
        return current.copy(busy = busy)
    }

    fun onExporting(
        current: PasswordVaultSyncSnapshot,
        exporting: Boolean
    ): PasswordVaultSyncSnapshot {
        return current.copy(exporting = exporting)
    }

    fun onRestoreRequiresRefresh(
        current: PasswordVaultSyncSnapshot,
        requiresRefresh: Boolean
    ): PasswordVaultSyncSnapshot {
        return current.copy(restoreRequiresRefresh = requiresRefresh)
    }
}

data class PasswordVaultSyncStatusUi(
    val title: String,
    val detail: String? = null,
    val isError: Boolean = false,
    val showUseKeyboardVersion: Boolean = false,
    val showRestoreFromLocal: Boolean = false,
    val restoreEnabled: Boolean = false,
    val restoreExplanation: String? = null,
    val showConfirmLegacyMigration: Boolean = false,
    val showCancelLegacyMigration: Boolean = false
)

object PasswordVaultSyncStatusFormatter {
    private const val PENDING = "Local changes pending sync"
    private const val RESTORE_UNAVAILABLE =
        "Keyboard restore is not available: connect to a keyboard with E104/E105 support and " +
            "refresh the vault. The local cache is kept unchanged."

    fun format(snapshot: PasswordVaultSyncSnapshot): PasswordVaultSyncStatusUi {
        val entry = snapshot.cacheEntry
        val decision = snapshot.decision
        val legacy = snapshot.legacyPreview
        val version = entry?.localRevision
        val pending = entry?.localChangePending == true
        val pendingSuffix = if (pending) PENDING else null
        val synced = snapshot.keyboard as? KeyboardSyncState.Synced
        val syncedRevision = synced?.revision
        val canUseKeyboardVersion = synced != null &&
            synced.hasVault &&
            synced.revisionSupported &&
            synced.revision != null
        val keyboardNoVault = synced != null && !synced.hasVault
        val legacyRetirementPending =
            entry != null && legacy != null && snapshot.legacyMigrationConfirmed

        fun baseTitle(text: String): String {
            return if (version != null) "Local cache version $version · $text" else text
        }

        fun legacyNote(): String? {
            if (legacy == null || entry != null) return null
            return "Legacy snapshot present (unknown revision): ${legacy.recordCount} records, " +
                "exported ${legacy.exportedAt}, device ${legacy.deviceName}."
        }

        fun legacyRetirementNote(): String? {
            if (!legacyRetirementPending) return null
            return "Legacy snapshot could not be removed; it is kept until a later sync or " +
                "confirmation succeeds."
        }

        if (snapshot.legacyMigrationConfirmed && entry == null &&
            (decision == PasswordVaultSyncDecision.Disconnected ||
                decision == PasswordVaultSyncDecision.NotSynced)
        ) {
            return PasswordVaultSyncStatusUi(
                title = "Legacy snapshot migration confirmed",
                detail = "Sync with this keyboard while connected to migrate the legacy snapshot " +
                    "to a per-keyboard cache. The legacy snapshot is untouched until then.",
                showCancelLegacyMigration = true
            )
        }

        return when (decision) {
            PasswordVaultSyncDecision.Disconnected -> PasswordVaultSyncStatusUi(
                title = if (version != null) {
                    "Local cache version $version · keyboard disconnected"
                } else {
                    "Keyboard disconnected"
                },
                detail = listOfNotNull(
                    pendingSuffix,
                    "Connect and refresh to compare the keyboard vault revision.",
                    legacyNote(),
                    legacyRetirementNote()
                ).joinToString(" ").ifBlank { null },
                showUseKeyboardVersion = false
            )

            PasswordVaultSyncDecision.NotSynced -> PasswordVaultSyncStatusUi(
                title = if (version != null) baseTitle("not synced") else "Keyboard not synced",
                detail = listOfNotNull(
                    pendingSuffix,
                    "Refresh the vault while connected to compare versions.",
                    legacyNote(),
                    legacyRetirementNote()
                ).joinToString(" ").ifBlank { null },
            )

            PasswordVaultSyncDecision.UnsupportedFirmware -> PasswordVaultSyncStatusUi(
                title = "Firmware update required",
                detail = if (version != null) {
                    "This firmware does not provide vault revision (E102 kind 3). Sync cache and " +
                        "v3 export are unavailable; local cache version $version was kept."
                } else {
                    "This firmware does not provide vault revision (E102 kind 3). Sync cache and " +
                        "v3 export are unavailable. Update the keyboard firmware."
                },
                isError = true
            )

            PasswordVaultSyncDecision.NoVaultNoCache -> PasswordVaultSyncStatusUi(
                title = "No password vault or local cache",
                detail = "Set up a vault on the keyboard and sync to create a local cache.",
            )

            PasswordVaultSyncDecision.CorruptCache -> PasswordVaultSyncStatusUi(
                title = "Local cache is unreadable",
                detail = if (keyboardNoVault) {
                    "The local cache entry for this keyboard is corrupt. The keyboard has no " +
                        "password vault; Set up or update the vault on the keyboard, then " +
                        "refresh. The local cache is kept unchanged."
                } else {
                    "The local cache entry for this keyboard is corrupt. Sync from the " +
                        "keyboard and explicitly choose Use keyboard version to replace it."
                },
                isError = true,
                showUseKeyboardVersion = canUseKeyboardVersion
            )

            PasswordVaultSyncDecision.LegacyCacheRequiresChoice -> PasswordVaultSyncStatusUi(
                title = "Legacy local cache without revision",
                detail = if (keyboardNoVault) {
                    "The local cache has no revision and is not attached to a keyboard " +
                        "version. The keyboard has no password vault; Set up or update the " +
                        "vault on the keyboard, then refresh. The local cache is kept " +
                        "unchanged and is never overwritten automatically."
                } else {
                    "The local cache has no revision and is not attached to a keyboard " +
                        "version. Sync from the keyboard and explicitly choose Use keyboard " +
                        "version to replace it; it is never overwritten automatically."
                },
                showUseKeyboardVersion = canUseKeyboardVersion
            )

            PasswordVaultSyncDecision.LegacySnapshotConfirmationRequired -> {
                val preview = legacy
                PasswordVaultSyncStatusUi(
                    title = "Legacy snapshot found · unknown revision",
                    detail = buildString {
                        if (preview != null) {
                            append("Legacy snapshot: ${preview.recordCount} records · exported ")
                            append("${preview.exportedAt} · device ${preview.deviceName}. ")
                        }
                        append("Confirm migration for this keyboard, then sync while connected ")
                        append("to create its per-keyboard cache at the keyboard revision. ")
                        append("Cancel keeps the legacy snapshot untouched and no cache is created.")
                    },
                    showConfirmLegacyMigration = true,
                    showCancelLegacyMigration = true
                )
            }

            PasswordVaultSyncDecision.InitializeCacheFromKeyboard -> PasswordVaultSyncStatusUi(
                title = "Creating local cache from keyboard",
                detail = syncedRevision?.let { "Keyboard vault version $it." }
            )

            PasswordVaultSyncDecision.InitializeCacheAndRetireLegacy ->
                PasswordVaultSyncStatusUi(
                    title = "Migrating legacy snapshot to this keyboard",
                    detail = syncedRevision?.let {
                        "Initializing local cache at keyboard version $it after confirmation; " +
                            "the legacy snapshot will be retired."
                    }
                )

            is PasswordVaultSyncDecision.ReplaceCacheFromKeyboard -> PasswordVaultSyncStatusUi(
                title = "Updating local cache to keyboard version " +
                    "${decision.keyboardRevision}",
                detail = "The keyboard vault revision is newer than the local cache; the local " +
                    "cache is replaced from the keyboard and local changes are not pushed.",
                isError = false
            )

            is PasswordVaultSyncDecision.CleanSynced -> PasswordVaultSyncStatusUi(
                title = "Local cache version ${decision.revision} · synced with keyboard",
                detail = listOfNotNull(
                    "The local cache matches the keyboard vault revision.",
                    legacyRetirementNote()
                ).joinToString(" "),
                showConfirmLegacyMigration = legacyRetirementPending
            )

            is PasswordVaultSyncDecision.ConflictEqualPending -> PasswordVaultSyncStatusUi(
                title = "Local cache version ${decision.revision} · conflict",
                detail = listOfNotNull(
                    "$PENDING. The local cache and keyboard are both at version " +
                        "${decision.revision}. Choose Use keyboard version to adopt the " +
                        "keyboard copy; restoring equal revisions is not supported.",
                    legacyRetirementNote()
                ).joinToString(" "),
                isError = true,
                showUseKeyboardVersion = canUseKeyboardVersion,
                showRestoreFromLocal = true,
                restoreEnabled = false,
                restoreExplanation = "Local restore requires a local revision newer than the " +
                    "keyboard; equal revisions cannot be pushed.",
                showConfirmLegacyMigration = legacyRetirementPending
            )

            is PasswordVaultSyncDecision.ConflictLocalNewer -> {
                val restoreReady = snapshot.restorePortAvailable &&
                    !snapshot.restoreRequiresRefresh &&
                    decision.localRevision > 0UL
                PasswordVaultSyncStatusUi(
                    title = "Local cache version ${decision.localRevision} is newer than " +
                        "keyboard version ${decision.keyboardRevision}",
                    detail = listOfNotNull(
                        "$PENDING. Choose Use keyboard version to replace the local cache, " +
                            "or restore the keyboard from the local cache with explicit " +
                            "confirmation. Nothing is pushed or overwritten automatically.",
                        legacyRetirementNote()
                    ).joinToString(" "),
                    isError = true,
                    showUseKeyboardVersion = canUseKeyboardVersion,
                    showRestoreFromLocal = true,
                    restoreEnabled = restoreReady,
                    showConfirmLegacyMigration = legacyRetirementPending,
                    restoreExplanation = when {
                        snapshot.restoreRequiresRefresh ->
                            PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE
                        decision.localRevision == 0UL ->
                            "Local revision must be greater than 0 to restore the keyboard."
                        snapshot.restorePortAvailable ->
                            "Explicit confirmation is required before writing the local cache to the keyboard."
                        else -> RESTORE_UNAVAILABLE
                    }
                )
            }

            PasswordVaultSyncDecision.PromptRestoreLocal -> {
                val restoreReady = snapshot.restorePortAvailable &&
                    !snapshot.restoreRequiresRefresh &&
                    (version ?: 0UL) > 0UL
                PasswordVaultSyncStatusUi(
                    title = "Keyboard has no password vault · local cache version " +
                        "${version ?: "?"}",
                    detail = buildString {
                        if (pending) append("$PENDING. ")
                        append("The local cache is kept unchanged; no automatic restore is performed.")
                    },
                    showRestoreFromLocal = true,
                    restoreEnabled = restoreReady,
                    restoreExplanation = when {
                        snapshot.restoreRequiresRefresh ->
                            PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE
                        (version ?: 0UL) == 0UL ->
                            "Local revision must be greater than 0 to restore the keyboard."
                        snapshot.restorePortAvailable ->
                            "Explicit confirmation is required before restoring the local cache to the keyboard."
                        else -> RESTORE_UNAVAILABLE
                    }
                )
            }
        }
    }
}
