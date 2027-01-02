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

/** Explicit SAF export path; never invoked automatically by cache updates. */
fun interface ExplicitBackupExportPort {
    fun export(payload: String, fileName: String)
}

data class VaultSyncDiskSnapshot(
    val cache: VaultCacheReadResult,
    val legacySnapshot: LegacySnapshotReadResult
)

sealed interface VaultCacheOperationResult {
    data class Saved(
        val entry: VaultCacheEntry,
        val legacyRetirementPending: Boolean = false,
        val legacyRetirementErrorClassName: String? = null
    ) : VaultCacheOperationResult
    data object NoLocalCache : VaultCacheOperationResult
    data class Rejected(val reason: String) : VaultCacheOperationResult
    data class Failed(
        val errorClassName: String,
        val previous: VaultCacheEntry?
    ) : VaultCacheOperationResult
}

sealed interface ExpectedPreviousCache {
    data object Unchecked : ExpectedPreviousCache
    data object Missing : ExpectedPreviousCache
    data object Legacy : ExpectedPreviousCache
    data object Corrupt : ExpectedPreviousCache
    data class Loaded(
        val address: String,
        val localRevision: ULong,
        val localChangePending: Boolean
    ) : ExpectedPreviousCache
}

fun VaultCacheReadResult.toExpectedPreviousCache(): ExpectedPreviousCache {
    return when (this) {
        VaultCacheReadResult.Missing -> ExpectedPreviousCache.Missing
        is VaultCacheReadResult.Legacy -> ExpectedPreviousCache.Legacy
        is VaultCacheReadResult.Corrupt -> ExpectedPreviousCache.Corrupt
        is VaultCacheReadResult.Loaded -> ExpectedPreviousCache.Loaded(
            address = entry.address,
            localRevision = entry.localRevision,
            localChangePending = entry.localChangePending
        )
    }
}

sealed interface LegacyRetirementResult {
    data object Retired : LegacyRetirementResult
    data object Missing : LegacyRetirementResult
    data class Failed(val errorClassName: String) : LegacyRetirementResult
}

sealed interface VaultBackupExportResult {
    data class Exported(val payload: String) : VaultBackupExportResult
    data object NoCache : VaultBackupExportResult
    data class Unreadable(val reason: String) : VaultBackupExportResult
    data class Failed(val errorClassName: String) : VaultBackupExportResult
}

/**
 * Coordinates per-address v3 local cache reads/mutations, legacy snapshot
 * migration, pending/accepted flags and explicit v3 export. All disk I/O runs
 * on the supplied dispatcher and all read-modify-write mutations are serialized
 * with a mutex so concurrent updates cannot clobber each other.
 */
class PasswordVaultSyncCoordinator(
    private val cacheStore: VaultCacheStore,
    private val legacyStore: LocalBackupStore,
    private val base64: Base64TextEncoder,
    private val clock: Clock = Clock.systemDefaultZone()
) {
    private val writeMutex = Mutex()

    fun currentTimestamp(): String = PasswordBackupExport.exportTimestamp(clock)

    suspend fun loadSnapshot(
        address: String?,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VaultSyncDiskSnapshot {
        val normalized = VaultCacheAddress.normalize(address)
        return withContext(dispatcher) {
            val cache = if (normalized == null) {
                VaultCacheReadResult.Missing
            } else {
                cacheStore.read(normalized)
            }
            val legacy = LegacyVaultSnapshotReader.read(legacyStore)
            VaultSyncDiskSnapshot(cache = cache, legacySnapshot = legacy)
        }
    }

    /**
     * Initializes or replaces the address cache from a keyboard download
     * (A=K, pending=false). When [retireLegacySnapshot] is true the legacy
     * single snapshot is deleted only after the new cache write succeeds.
     */
    suspend fun replaceCacheFromKeyboard(
        address: String,
        revision: ULong,
        deviceName: String,
        meta: VaultMeta,
        records: List<VaultRecord>,
        savedAt: String = currentTimestamp(),
        retireLegacySnapshot: Boolean = false,
        expectedPrevious: ExpectedPreviousCache = ExpectedPreviousCache.Unchecked,
        allowRevisionDowngrade: Boolean = false,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VaultCacheOperationResult {
        val normalized = VaultCacheAddress.normalize(address)
            ?: return VaultCacheOperationResult.Rejected("Invalid BLE address")
        return withContext(dispatcher) {
            writeMutex.withLock {
                val entry = try {
                    createCacheEntryFromKeyboard(
                        address = normalized,
                        revision = revision,
                        deviceName = deviceName,
                        savedAt = savedAt,
                        meta = meta,
                        records = records
                    )
                } catch (e: IllegalArgumentException) {
                    return@withLock VaultCacheOperationResult.Rejected("Invalid vault data")
                }
                val actual = cacheStore.read(normalized)
                validateExpectedPrevious(normalized, expectedPrevious, actual)?.let {
                    return@withLock VaultCacheOperationResult.Rejected(it)
                }
                val previous = (actual as? VaultCacheReadResult.Loaded)?.entry
                if (!allowRevisionDowngrade && previous != null &&
                    revision < previous.localRevision
                ) {
                    return@withLock VaultCacheOperationResult.Rejected(
                        "Refusing to overwrite newer local cache revision"
                    )
                }
                try {
                    cacheStore.write(entry)
                    var retirementPending = false
                    var retirementError: String? = null
                    if (retireLegacySnapshot) {
                        when (val retirement = retireLegacyLocked()) {
                            LegacyRetirementResult.Retired,
                            LegacyRetirementResult.Missing -> Unit
                            is LegacyRetirementResult.Failed -> {
                                retirementPending = true
                                retirementError = retirement.errorClassName
                            }
                        }
                    }
                    VaultCacheOperationResult.Saved(
                        entry = entry,
                        legacyRetirementPending = retirementPending,
                        legacyRetirementErrorClassName = retirementError
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VaultCacheOperationResult.Failed(
                        errorClassName = e.javaClass.simpleName,
                        previous = previous
                    )
                }
            }
        }
    }

    /**
     * Retries removing the legacy single snapshot after a previously confirmed
     * migration whose cache write succeeded but snapshot deletion failed.
     */
    suspend fun retireLegacySnapshot(
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): LegacyRetirementResult {
        return withContext(dispatcher) {
            writeMutex.withLock {
                retireLegacyLocked()
            }
        }
    }

    private fun retireLegacyLocked(): LegacyRetirementResult {
        return try {
            if (legacyStore.delete()) {
                LegacyRetirementResult.Retired
            } else if (legacyStore.read() is LocalBackupReadResult.Missing) {
                LegacyRetirementResult.Missing
            } else {
                LegacyRetirementResult.Failed("DeleteReturnedFalse")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LegacyRetirementResult.Failed(e.javaClass.simpleName)
        }
    }

    private fun validateExpectedPrevious(
        targetAddress: String,
        expected: ExpectedPreviousCache,
        actual: VaultCacheReadResult
    ): String? {
        return when (expected) {
            ExpectedPreviousCache.Unchecked -> null
            ExpectedPreviousCache.Missing ->
                if (actual is VaultCacheReadResult.Missing) null
                else "Local cache changed since it was read"
            ExpectedPreviousCache.Legacy ->
                if (actual is VaultCacheReadResult.Legacy) null
                else "Local cache changed since it was read"
            ExpectedPreviousCache.Corrupt ->
                if (actual is VaultCacheReadResult.Corrupt) null
                else "Local cache changed since it was read"
            is ExpectedPreviousCache.Loaded -> {
                val expectedAddress = VaultCacheAddress.normalize(expected.address)
                when {
                    expectedAddress == null || expectedAddress != targetAddress ->
                        "Cache address mismatch"
                    actual !is VaultCacheReadResult.Loaded ->
                        "Local cache changed since it was read"
                    actual.entry.address != expectedAddress ||
                        actual.entry.localRevision != expected.localRevision ||
                        actual.entry.localChangePending != expected.localChangePending ->
                        "Local cache changed since it was read"
                    else -> null
                }
            }
        }
    }

    suspend fun markLocalChangePending(
        address: String,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VaultCacheOperationResult {
        return mutateEntry(address, dispatcher) { entry ->
            VaultCacheUpdateResult.Updated(markLocalChangePending(entry))
        }
    }

    suspend fun markAcceptedByKeyboard(
        address: String,
        revision: ULong,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VaultCacheOperationResult {
        return mutateEntry(address, dispatcher) { entry ->
            markAcceptedByKeyboard(entry, revision)
        }
    }

    suspend fun importBackup(
        address: String,
        backup: ParsedPasswordBackup,
        gate: ImportGateResult,
        savedAt: String = currentTimestamp(),
        expectedPrevious: ExpectedPreviousCache = ExpectedPreviousCache.Unchecked,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VaultCacheOperationResult {
        val normalized = VaultCacheAddress.normalize(address)
            ?: return VaultCacheOperationResult.Rejected("Invalid BLE address")
        return withContext(dispatcher) {
            writeMutex.withLock {
                if (!gate.allowed) {
                    return@withLock VaultCacheOperationResult.Rejected(
                        "Import gate blocked: ${gate.reason.name}"
                    )
                }
                val actual = cacheStore.read(normalized)
                validateExpectedPrevious(normalized, expectedPrevious, actual)?.let {
                    return@withLock VaultCacheOperationResult.Rejected(it)
                }
                val previous = when (actual) {
                    is VaultCacheReadResult.Loaded -> {
                        if (actual.entry.address != normalized) {
                            return@withLock VaultCacheOperationResult.Rejected(
                                "Cache address mismatch"
                            )
                        }
                        actual.entry
                    }
                    VaultCacheReadResult.Missing -> return@withLock VaultCacheOperationResult.NoLocalCache
                    is VaultCacheReadResult.Legacy ->
                        return@withLock VaultCacheOperationResult.Rejected("Legacy local cache")
                    is VaultCacheReadResult.Corrupt ->
                        return@withLock VaultCacheOperationResult.Rejected("Local cache is corrupt")
                }
                when (val result = importBackupToCache(previous, backup, savedAt)) {
                    is ImportBackupToCacheResult.Applied -> {
                        try {
                            cacheStore.write(result.entry)
                            VaultCacheOperationResult.Saved(result.entry)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            VaultCacheOperationResult.Failed(
                                errorClassName = e.javaClass.simpleName,
                                previous = previous
                            )
                        }
                    }
                    ImportBackupToCacheResult.NoLocalCache ->
                        VaultCacheOperationResult.NoLocalCache
                    is ImportBackupToCacheResult.Rejected ->
                        VaultCacheOperationResult.Rejected(result.reason)
                }
            }
        }
    }

    suspend fun buildExportPayload(
        address: String,
        exportedAt: String = currentTimestamp(),
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VaultBackupExportResult {
        val normalized = VaultCacheAddress.normalize(address)
            ?: return VaultBackupExportResult.NoCache
        return withContext(dispatcher) {
            when (val read = cacheStore.read(normalized)) {
                VaultCacheReadResult.Missing -> VaultBackupExportResult.NoCache
                is VaultCacheReadResult.Legacy ->
                    VaultBackupExportResult.Unreadable("Legacy local cache has no revision")
                is VaultCacheReadResult.Corrupt ->
                    VaultBackupExportResult.Unreadable("Local cache is corrupt")
                is VaultCacheReadResult.Loaded -> {
                    try {
                        VaultBackupExportResult.Exported(
                            PasswordBackupExport.buildPayloadFromCache(
                                entry = read.entry,
                                exportedAt = exportedAt,
                                base64 = base64
                            )
                        )
                    } catch (e: IllegalArgumentException) {
                        VaultBackupExportResult.Unreadable("Local cache is invalid")
                    }
                }
            }
        }
    }

    /**
     * Explicit export only: reads the active cache for [address], builds a v3
     * payload with `vault_revision = A`, and hands it to [port]. It never
     * increments A, never clears pending and never modifies the cache.
     */
    suspend fun exportExplicit(
        address: String,
        fileName: String,
        exportedAt: String = currentTimestamp(),
        port: ExplicitBackupExportPort? = null,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VaultBackupExportResult {
        val result = buildExportPayload(address, exportedAt, dispatcher)
        if (result !is VaultBackupExportResult.Exported) return result
        val targetPort = port ?: return VaultBackupExportResult.Failed("NoExportPort")
        return withContext(dispatcher) {
            try {
                targetPort.export(result.payload, fileName)
                result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                VaultBackupExportResult.Failed(e.javaClass.simpleName)
            }
        }
    }

    private suspend fun mutateEntry(
        address: String,
        dispatcher: CoroutineDispatcher,
        transform: (VaultCacheEntry) -> VaultCacheUpdateResult
    ): VaultCacheOperationResult {
        val normalized = VaultCacheAddress.normalize(address)
            ?: return VaultCacheOperationResult.Rejected("Invalid BLE address")
        return withContext(dispatcher) {
            writeMutex.withLock {
                val previous = when (val read = cacheStore.read(normalized)) {
                    is VaultCacheReadResult.Loaded -> read.entry
                    VaultCacheReadResult.Missing -> return@withLock VaultCacheOperationResult.NoLocalCache
                    is VaultCacheReadResult.Legacy ->
                        return@withLock VaultCacheOperationResult.Rejected("Legacy local cache")
                    is VaultCacheReadResult.Corrupt ->
                        return@withLock VaultCacheOperationResult.Rejected("Local cache is corrupt")
                }
                when (val result = transform(previous)) {
                    is VaultCacheUpdateResult.Rejected ->
                        VaultCacheOperationResult.Rejected(result.reason)
                    is VaultCacheUpdateResult.Updated -> {
                        try {
                            cacheStore.write(result.entry)
                            VaultCacheOperationResult.Saved(result.entry)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            VaultCacheOperationResult.Failed(
                                errorClassName = e.javaClass.simpleName,
                                previous = previous
                            )
                        }
                    }
                }
            }
        }
    }
}
