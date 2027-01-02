// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream

/**
 * Errors produced while talking to the keyboard's password backup characteristics.
 * The [transient] flag controls whether the client may retry the operation.
 */
sealed interface VaultRevisionResult {
    data class Supported(val revision: ULong) : VaultRevisionResult
    data object Unsupported : VaultRevisionResult
    data class Error(val message: String) : VaultRevisionResult
    data class Cancelled(val message: String) : VaultRevisionResult
}

/** Injectable reader for the current keyboard vault revision (kind 3). */
interface VaultRevisionReader {
    suspend fun readRevision(): VaultRevisionResult
}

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
 * E102 name-keyed select, E101 chunked data). Implementations must not
 * interpret blob contents; they only move bytes.
 */
interface PasswordBackupTransport {
    suspend fun writeSelect(kind: Int, offset: Int, name: String?)
    suspend fun readData(): ByteArray
}

/**
 * Encodes the variable E102 select payload (max 19 bytes):
 * [kind, offset_lo, offset_hi, name_len, name ASCII bytes...].
 * Kinds: 0 = raw vault meta blob, 1 = streamed name-list blob,
 * 2 = raw record blob selected by trimmed plaintext name.
 */
object PasswordBackupSelectCodec {
    const val KIND_META = 0
    const val KIND_NAME_LIST = 1
    const val KIND_RECORD = 2
    const val KIND_REVISION = 3
    const val MAX_FRAME_LENGTH = 19

    fun encode(kind: Int, offset: Int, name: String? = null): ByteArray {
        require(kind in KIND_META..KIND_REVISION) { "Invalid select kind: $kind" }
        require(offset in 0..0xFFFF) { "Invalid select offset: $offset" }
        val nameBytes: ByteArray = when (kind) {
            KIND_META, KIND_NAME_LIST, KIND_REVISION -> {
                require(name == null || name.isEmpty()) {
                    "Select kind $kind does not take a name"
                }
                ByteArray(0)
            }
            else -> {
                require(name != null) { "Select kind $kind requires a name" }
                require(name.isNotEmpty()) { "Select kind $kind requires a non-empty name" }
                require(PasswordNameRules.trimAsciiSpaces(name) == name) {
                    "Record name must not have leading or trailing spaces"
                }
                val validation = PasswordNameRules.validate(name)
                require(validation is PasswordNameValidation.Valid) {
                    "Invalid record name: ${
                        (validation as? PasswordNameValidation.Invalid)?.error?.message
                    }"
                }
                val bytes = name.toByteArray(Charsets.UTF_8)
                require(bytes.size == name.length &&
                    bytes.size in PasswordVaultLimits.NAME_MIN_LENGTH..
                    PasswordVaultLimits.NAME_MAX_LENGTH
                ) {
                    "Record name must be 1-15 printable ASCII bytes"
                }
                require(bytes.all { (it.toInt() and 0xFF) in 0x20..0x7E }) {
                    "Record name must be printable ASCII"
                }
                bytes
            }
        }
        val out = ByteArray(4 + nameBytes.size)
        require(out.size <= MAX_FRAME_LENGTH) { "Select frame exceeds $MAX_FRAME_LENGTH bytes" }
        out[0] = kind.toByte()
        out[1] = (offset and 0xFF).toByte()
        out[2] = ((offset shr 8) and 0xFF).toByte()
        out[3] = nameBytes.size.toByte()
        System.arraycopy(nameBytes, 0, out, 4, nameBytes.size)
        return out
    }
}

sealed interface VaultReadResult {
    data class Unsupported(val message: String) : VaultReadResult
    object Uninitialized : VaultReadResult
    data class Empty(val meta: VaultMeta) : VaultReadResult
    data class Records(
        val meta: VaultMeta,
        val records: List<VaultRecord>,
        val corruptNames: List<String>
    ) : VaultReadResult
    data class Error(val message: String) : VaultReadResult
    data class Cancelled(val message: String) : VaultReadResult
}

/**
 * Reads the name list, metadata and records through a [PasswordBackupTransport].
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
            val nameListBytes = try {
                readBlob(
                    kind = PasswordBackupSelectCodec.KIND_NAME_LIST,
                    name = null,
                    maxLength = PasswordVaultLimits.NAME_LIST_MAX_LENGTH
                )
            } catch (e: PasswordBackupException.OversizedBlob) {
                return VaultReadResult.Error("Vault name list is oversize: ${e.message}")
            }
            val names = try {
                VaultNameListParser.parse(nameListBytes)
            } catch (e: VaultFormatException) {
                if (looksLikeLegacyVaultBlob(nameListBytes)) {
                    return VaultReadResult.Unsupported(
                        "Firmware uses an unsupported password backup protocol"
                    )
                }
                return VaultReadResult.Error("Invalid vault name list: ${e.message}")
            }

            val metaBytes = try {
                readBlob(
                    kind = PasswordBackupSelectCodec.KIND_META,
                    name = null,
                    maxLength = PasswordVaultLimits.META_LENGTH
                )
            } catch (e: PasswordBackupException.OversizedBlob) {
                return VaultReadResult.Error("Vault metadata is oversize: ${e.message}")
            }
            if (metaBytes.isEmpty()) {
                return if (names.isEmpty()) {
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
            if (names.isEmpty()) {
                return VaultReadResult.Empty(meta)
            }

            val records = ArrayList<VaultRecord>(names.size)
            val corruptNames = ArrayList<String>()
            for (name in names) {
                val blob = try {
                    readBlob(
                        kind = PasswordBackupSelectCodec.KIND_RECORD,
                        name = name,
                        maxLength = PasswordVaultLimits.RECORD_MAX_LENGTH
                    )
                } catch (e: PasswordBackupException.OversizedBlob) {
                    corruptNames.add(name)
                    continue
                } catch (e: PasswordBackupException.MalformedData) {
                    corruptNames.add(name)
                    continue
                }
                if (blob.isEmpty()) {
                    corruptNames.add(name)
                    continue
                }
                try {
                    val record = VaultRecordParser.parse(blob)
                    if (record.name != name) {
                        corruptNames.add(name)
                    } else {
                        records.add(record)
                    }
                } catch (e: VaultFormatException) {
                    corruptNames.add(name)
                }
            }
            VaultReadResult.Records(meta, records, corruptNames)
        } catch (e: PasswordBackupException.Unsupported) {
            VaultReadResult.Unsupported(e.message ?: "Firmware does not support password backup")
        } catch (e: PasswordBackupException.Cancelled) {
            VaultReadResult.Cancelled(e.message ?: "Password vault read cancelled")
        } catch (e: PasswordBackupException.OversizedBlob) {
            VaultReadResult.Error("Vault blob is oversize: ${e.message}")
        } catch (e: PasswordBackupException) {
            VaultReadResult.Error(e.message ?: "Password vault read failed")
        } catch (e: CancellationException) {
            throw e
        }
    }

    /**
     * Reads a blob with chunked select(kind, offset, name) + read until an
     * empty read (EOF), bounded by [maxLength] and a chunk iteration cap.
     */
    private suspend fun readBlob(
        kind: Int,
        name: String?,
        maxLength: Int
    ): ByteArray {
        val output = ByteArrayOutputStream()
        var offset = 0
        var iterations = 0
        val maxIterations = maxLength + 4
        val description = if (name == null) "kind=$kind" else "kind=$kind name=$name"
        while (true) {
            iterations++
            if (iterations > maxIterations) {
                throw PasswordBackupException.MalformedData(
                    "Blob $description exceeded chunk limit"
                )
            }
            val chunk = retrying("select/read $description offset=$offset") {
                transport.writeSelect(kind, offset, name)
                transport.readData()
            }
            if (chunk.isEmpty()) {
                break
            }
            if (chunk.size > maxLength - output.size()) {
                throw PasswordBackupException.OversizedBlob(
                    "Blob $description exceeds $maxLength bytes"
                )
            }
            output.write(chunk)
            offset += chunk.size
            if (offset > 0xFFFF) {
                throw PasswordBackupException.OversizedBlob(
                    "Blob $description offset overflow"
                )
            }
        }
        return output.toByteArray()
    }

    /**
     * Reads the current vault revision via kind 3 (8-byte unsigned little-endian
     * payload). Callers must only use this after the vault metadata was read as
     * initialized; an uninitialized vault takes the no-vault path instead.
     *
     * Only genuine protocol-level unsupported responses map to Unsupported:
     * explicitly rejected kind-3 select writes with an allow-listed
     * request-not-supported GATT status (0x06), app-level Unsupported,
     * missing/wrong-length payloads and malformed/oversized bounded reads.
     * Timeouts, authentication/encryption/permission failures, write-not-permitted,
     * in-flight/start/drain failures and all other transport errors map to Error
     * so callers can retry instead of treating them as old firmware.
     */
    suspend fun readVaultRevision(): VaultRevisionResult {
        return try {
            val bytes = readRevisionBlob()
            val revision = VaultRevisionCodec.decodeUInt64LE(bytes)
                ?: return VaultRevisionResult.Unsupported
            VaultRevisionResult.Supported(revision)
        } catch (e: PasswordBackupException.Unsupported) {
            VaultRevisionResult.Unsupported
        } catch (e: PasswordBackupException.OversizedBlob) {
            VaultRevisionResult.Unsupported
        } catch (e: PasswordBackupException.MalformedData) {
            VaultRevisionResult.Unsupported
        } catch (e: PasswordBackupException.Disconnected) {
            VaultRevisionResult.Error(e.message ?: "Keyboard is not connected")
        } catch (e: PasswordBackupException.Cancelled) {
            VaultRevisionResult.Cancelled(e.message ?: "Password operation cancelled")
        } catch (e: PasswordBackupException) {
            VaultRevisionResult.Error(e.message ?: "Password vault revision read failed")
        } catch (e: CancellationException) {
            throw e
        }
    }

    private suspend fun readRevisionBlob(): ByteArray {
        val output = ByteArrayOutputStream()
        var offset = 0
        var iterations = 0
        val maxIterations = 8 + 4
        while (true) {
            iterations++
            if (iterations > maxIterations) {
                throw PasswordBackupException.MalformedData(
                    "Blob kind=${PasswordBackupSelectCodec.KIND_REVISION} exceeded chunk limit"
                )
            }
            val chunk = retrying(
                "select/read kind=${PasswordBackupSelectCodec.KIND_REVISION} offset=$offset"
            ) {
                try {
                    transport.writeSelect(
                        PasswordBackupSelectCodec.KIND_REVISION,
                        offset,
                        null
                    )
                } catch (e: PasswordBackupException.TransportFailure) {
                    if (e.status in PROTOCOL_NOT_SUPPORTED_GATT_STATUSES) {
                        throw PasswordBackupException.Unsupported(
                            "Firmware does not support vault revision selection"
                        )
                    }
                    throw e
                }
                transport.readData()
            }
            if (chunk.isEmpty()) break
            if (chunk.size > 8 - output.size()) {
                throw PasswordBackupException.OversizedBlob(
                    "Blob kind=${PasswordBackupSelectCodec.KIND_REVISION} exceeds 8 bytes"
                )
            }
            output.write(chunk)
            offset += chunk.size
            if (offset > 0xFFFF) {
                throw PasswordBackupException.OversizedBlob(
                    "Blob kind=${PasswordBackupSelectCodec.KIND_REVISION} offset overflow"
                )
            }
        }
        return output.toByteArray()
    }

    companion object {
        // GATT 0x06 REQUEST_NOT_SUPPORTED is the only allow-listed status that
        // proves the keyboard rejected the kind-3 select at the protocol level.
        private val PROTOCOL_NOT_SUPPORTED_GATT_STATUSES = setOf(0x06)
    }

    private fun looksLikeLegacyVaultBlob(bytes: ByteArray): Boolean {
        if (bytes.size < 2) return false
        val first = bytes[0]
        val second = bytes[1]
        return (first == 'P'.code.toByte() && second == 'R'.code.toByte()) ||
            (first == 'P'.code.toByte() && second == 'M'.code.toByte())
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
