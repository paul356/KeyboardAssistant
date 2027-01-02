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
    data class Saved(val entry: VaultCacheEntry) : VaultCacheOperationResult
    data object NoLocalCache : VaultCacheOperationResult
    data class Rejected(val reason: String) : VaultCacheOperationResult
    data class Failed(
        val errorClassName: String,
        val previous: VaultCacheEntry?
    ) : VaultCacheOperationResult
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

    suspend fun loadCache(
        address: String?,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VaultCacheReadResult {
        val normalized = VaultCacheAddress.normalize(address)
        return withContext(dispatcher) {
            if (normalized == null) {
                VaultCacheReadResult.Missing
            } else {
                cacheStore.read(normalized)
            }
        }
    }

    suspend fun loadLegacySnapshot(
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): LegacySnapshotReadResult {
        return withContext(dispatcher) {
            LegacyVaultSnapshotReader.read(legacyStore)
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
                val previous = (cacheStore.read(normalized) as? VaultCacheReadResult.Loaded)?.entry
                try {
                    cacheStore.write(entry)
                    if (retireLegacySnapshot) {
                        legacyStore.delete()
                    }
                    VaultCacheOperationResult.Saved(entry)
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
        savedAt: String = currentTimestamp(),
        dispatcher: CoroutineDispatcher = Dispatchers.IO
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
        return try {
            targetPort.export(result.payload, fileName)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VaultBackupExportResult.Failed(e.javaClass.simpleName)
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
