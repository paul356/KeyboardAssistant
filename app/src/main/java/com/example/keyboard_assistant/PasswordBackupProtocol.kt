// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream

/**
 * Errors produced while talking to the keyboard's password backup characteristics.
 * The [transient] flag controls whether the client may retry the operation.
 */
sealed class PasswordBackupException(
    message: String,
    val transient: Boolean = false
) : Exception(message) {
    class Unsupported(
        message: String = "Firmware does not support password backup"
    ) : PasswordBackupException(message, transient = false)

    class Timeout(
        message: String = "Bluetooth operation timed out"
    ) : PasswordBackupException(message, transient = true)

    class TransportFailure(
        message: String = "Bluetooth operation failed",
        val status: Int? = null,
        transient: Boolean = true
    ) : PasswordBackupException(message, transient)

    class Disconnected(
        message: String = "Keyboard is not connected"
    ) : PasswordBackupException(message, transient = false)

    class Cancelled(
        message: String = "Password vault read cancelled"
    ) : PasswordBackupException(message, transient = false)

    class MalformedData(
        message: String
    ) : PasswordBackupException(message, transient = false)

    class OversizedBlob(
        message: String
    ) : PasswordBackupException(message, transient = false)
}

/**
 * Transport abstraction for the read-only backup protocol (characteristics
 * E103 index, E102 select, E101 data). Implementations must not interpret
 * blob contents; they only move bytes.
 */
interface PasswordBackupTransport {
    suspend fun readIndex(): ByteArray
    suspend fun writeSelect(selector: Int, offset: Int)
    suspend fun readData(): ByteArray
}

/**
 * Encodes the 4-byte E102 select/seek payload:
 * [selector, offset_lo, offset_hi, 0].
 */
object PasswordBackupSelectCodec {
    fun encode(selector: Int, offset: Int): ByteArray {
        require(selector in 0..PasswordVaultLimits.ID_MAX) { "Invalid selector: $selector" }
        require(offset in 0..0xFFFF) { "Invalid offset: $offset" }
        return byteArrayOf(
            selector.toByte(),
            (offset and 0xFF).toByte(),
            ((offset shr 8) and 0xFF).toByte(),
            0
        )
    }
}

sealed interface VaultReadResult {
    data class Unsupported(val message: String) : VaultReadResult
    object Uninitialized : VaultReadResult
    data class Empty(val meta: VaultMeta) : VaultReadResult
    data class Records(
        val meta: VaultMeta,
        val records: List<VaultRecord>,
        val corruptIds: List<Int>
    ) : VaultReadResult
    data class Error(val message: String) : VaultReadResult
    data class Cancelled(val message: String) : VaultReadResult
}

/**
 * Reads the index, metadata and records through a [PasswordBackupTransport].
 *
 * The client never decrypts anything and only performs reads plus E102 select
 * writes. Transient transport failures are retried a bounded number of times
 * (redo select + read for a chunk); malformed data, unsupported firmware and
 * cancellations are never retried.
 */
class PasswordBackupClient(
    private val transport: PasswordBackupTransport,
    private val maxRetries: Int = 2,
    private val onRetry: ((description: String, attempt: Int) -> Unit)? = null
) {
    init {
        require(maxRetries >= 0) { "maxRetries must be non-negative" }
    }

    suspend fun readVault(): VaultReadResult {
        return try {
            val indexBytes = retrying("index") { transport.readIndex() }
            val ids = try {
                VaultIndexParser.parse(indexBytes)
            } catch (e: VaultFormatException) {
                return VaultReadResult.Error("Invalid vault index: ${e.message}")
            }

            val metaBytes = readBlob(selector = 0, maxLength = PasswordVaultLimits.META_LENGTH)
            if (metaBytes.isEmpty()) {
                return if (ids.isEmpty()) {
                    VaultReadResult.Uninitialized
                } else {
                    VaultReadResult.Error("Vault metadata is missing")
                }
            }
            val meta = try {
                VaultMetaParser.parse(metaBytes)
            } catch (e: VaultFormatException) {
                return VaultReadResult.Error("Vault metadata is corrupt: ${e.message}")
            }
            if (ids.isEmpty()) {
                return VaultReadResult.Empty(meta)
            }

            val records = ArrayList<VaultRecord>(ids.size)
            val corruptIds = ArrayList<Int>()
            for (id in ids) {
                val blob = try {
                    readBlob(selector = id, maxLength = PasswordVaultLimits.RECORD_MAX_LENGTH)
                } catch (e: PasswordBackupException.OversizedBlob) {
                    corruptIds.add(id)
                    continue
                } catch (e: PasswordBackupException.MalformedData) {
                    corruptIds.add(id)
                    continue
                }
                if (blob.isEmpty()) {
                    corruptIds.add(id)
                    continue
                }
                try {
                    records.add(VaultRecordParser.parse(blob, id))
                } catch (e: VaultFormatException) {
                    corruptIds.add(id)
                }
            }
            VaultReadResult.Records(meta, records, corruptIds)
        } catch (e: PasswordBackupException.Unsupported) {
            VaultReadResult.Unsupported(e.message ?: "Firmware does not support password backup")
        } catch (e: PasswordBackupException.Cancelled) {
            VaultReadResult.Cancelled(e.message ?: "Password vault read cancelled")
        } catch (e: PasswordBackupException.OversizedBlob) {
            VaultReadResult.Error("Vault metadata is oversize: ${e.message}")
        } catch (e: PasswordBackupException) {
            VaultReadResult.Error(e.message ?: "Password vault read failed")
        } catch (e: CancellationException) {
            throw e
        }
    }

    /**
     * Reads a blob with chunked select/offset + read until an empty read (EOF).
     */
    private suspend fun readBlob(selector: Int, maxLength: Int): ByteArray {
        val output = ByteArrayOutputStream()
        var offset = 0
        var iterations = 0
        val maxIterations = maxLength + 4
        while (true) {
            iterations++
            if (iterations > maxIterations) {
                throw PasswordBackupException.MalformedData(
                    "Blob selector=$selector exceeded chunk limit"
                )
            }
            val chunk = retrying("select/read selector=$selector offset=$offset") {
                transport.writeSelect(selector, offset)
                transport.readData()
            }
            if (chunk.isEmpty()) {
                break
            }
            if (chunk.size > maxLength - output.size()) {
                throw PasswordBackupException.OversizedBlob(
                    "Blob selector=$selector exceeds $maxLength bytes"
                )
            }
            output.write(chunk)
            offset += chunk.size
            if (offset > 0xFFFF) {
                throw PasswordBackupException.OversizedBlob(
                    "Blob selector=$selector offset overflow"
                )
            }
        }
        return output.toByteArray()
    }

    private suspend fun <T> retrying(description: String, block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: PasswordBackupException) {
                if (!e.transient || attempt >= maxRetries) {
                    throw e
                }
                attempt++
                onRetry?.invoke(description, attempt)
            }
        }
    }
}
