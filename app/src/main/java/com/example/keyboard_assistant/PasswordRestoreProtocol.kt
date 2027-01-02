// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Wire-format constants for the encrypted vault restore protocol on the same
 * 0x181C E104 (command write) / E105 (8-byte result read) characteristics.
 * All multi-byte fields are little-endian and every command frame starts with
 * protocol version 1.
 */
object PasswordRestoreLimits {
    const val PROTOCOL_VERSION = 1
    const val MAX_FRAME_LENGTH = PasswordAdminLimits.MAX_FRAME_LENGTH
    const val RESULT_LENGTH = 8
    const val BEGIN_LENGTH = 12
    const val META_HEADER_LENGTH = 2
    const val META_FRAME_LENGTH = META_HEADER_LENGTH + PasswordVaultLimits.META_LENGTH
    const val RECORD_HEADER_LENGTH = 5
    const val COMMIT_LENGTH = 10
    const val ABORT_LENGTH = 2
    const val RECORD_BLOB_MIN_LENGTH = PasswordVaultLimits.RECORD_MIN_LENGTH
    const val RECORD_BLOB_MAX_LENGTH = PasswordVaultLimits.RECORD_MAX_LENGTH
    const val MAX_RECORDS = PasswordBackupJson.MAX_RECORDS
}

object PasswordRestoreOpcodes {
    const val BEGIN = 5
    const val META = 6
    const val RECORD = 7
    const val COMMIT = 8
    const val ABORT = 9
    val ALL: Set<Int> = setOf(BEGIN, META, RECORD, COMMIT, ABORT)
    fun isSupported(opcode: Int): Boolean = opcode in ALL
}

enum class PasswordRestoreStatus(val code: Int) {
    OK(0),
    INVALID_ARG(1),
    FULL(5),
    BUSY(8),
    INTERNAL(9),
    REVISION_STALE(12),
    REVISION_REQUIRED(13),
    NOT_ACTIVE(14),
    SEQUENCE(15),
    INCOMPLETE(16);

    companion object {
        fun fromCode(code: Int): PasswordRestoreStatus? = entries.firstOrNull { it.code == code }
    }
}

object PasswordRestoreMessages {
    const val REFRESH_REQUIRED_MESSAGE = "Refresh the password vault before retrying"

    fun describe(status: PasswordRestoreStatus): String {
        return when (status) {
            PasswordRestoreStatus.OK -> "Success"
            PasswordRestoreStatus.INVALID_ARG -> "Keyboard rejected the restore request (invalid argument)"
            PasswordRestoreStatus.FULL -> "Keyboard password vault is full"
            PasswordRestoreStatus.BUSY -> "Keyboard is busy"
            PasswordRestoreStatus.INTERNAL -> "Keyboard internal error during restore"
            PasswordRestoreStatus.REVISION_STALE ->
                "Keyboard vault revision is newer than or equal to the local revision"
            PasswordRestoreStatus.REVISION_REQUIRED ->
                "Keyboard requires a vault revision for restore"
            PasswordRestoreStatus.NOT_ACTIVE -> "No active restore staging session on the keyboard"
            PasswordRestoreStatus.SEQUENCE -> "Restore record sequence mismatch"
            PasswordRestoreStatus.INCOMPLETE -> "Restore commit is incomplete"
        }
    }
}

class PasswordRestoreValidationException(message: String) : Exception(message)

/**
 * Validates and encodes restore frames. Invalid arguments are rejected before
 * any BLE write. Revision fields always encode the local cache revision A.
 */
object PasswordRestoreEncoder {
    private const val COUNT_MAX = PasswordRestoreLimits.MAX_RECORDS

    fun encodeBegin(count: Int, revision: ULong): ByteArray {
        if (count !in 0..COUNT_MAX) {
            throw PasswordRestoreValidationException("Invalid record count: $count")
        }
        if (revision == ULong.MAX_VALUE) {
            throw PasswordRestoreValidationException("Local revision cannot be UINT64_MAX")
        }
        val out = ByteArray(PasswordRestoreLimits.BEGIN_LENGTH)
        out[0] = PasswordRestoreLimits.PROTOCOL_VERSION.toByte()
        out[1] = PasswordRestoreOpcodes.BEGIN.toByte()
        out[2] = (count and 0xFF).toByte()
        out[3] = ((count shr 8) and 0xFF).toByte()
        val revisionBytes = VaultRevisionCodec.encodeUInt64LE(revision)
        System.arraycopy(revisionBytes, 0, out, 4, 8)
        revisionBytes.fill(0)
        return out
    }

    fun encodeMeta(meta: VaultMeta): ByteArray = encodeMetaRaw(meta.raw)

    fun encodeMetaRaw(metaRaw: ByteArray): ByteArray {
        if (metaRaw.size != PasswordVaultLimits.META_LENGTH) {
            throw PasswordRestoreValidationException(
                "Invalid vault metadata length: ${metaRaw.size}"
            )
        }
        val out = ByteArray(PasswordRestoreLimits.META_FRAME_LENGTH)
        out[0] = PasswordRestoreLimits.PROTOCOL_VERSION.toByte()
        out[1] = PasswordRestoreOpcodes.META.toByte()
        System.arraycopy(metaRaw, 0, out, PasswordRestoreLimits.META_HEADER_LENGTH, metaRaw.size)
        return out
    }

    fun encodeRecord(slot: Int, blob: ByteArray, count: Int = COUNT_MAX): ByteArray {
        if (count !in 0..COUNT_MAX) {
            throw PasswordRestoreValidationException("Invalid record count: $count")
        }
        if (slot !in 0 until count) {
            throw PasswordRestoreValidationException("Record slot out of range: $slot/$count")
        }
        if (blob.size !in PasswordRestoreLimits.RECORD_BLOB_MIN_LENGTH..
            PasswordRestoreLimits.RECORD_BLOB_MAX_LENGTH
        ) {
            throw PasswordRestoreValidationException(
                "Invalid record blob length: ${blob.size}"
            )
        }
        val frameLength = PasswordRestoreLimits.RECORD_HEADER_LENGTH + blob.size
        if (frameLength > PasswordRestoreLimits.MAX_FRAME_LENGTH) {
            throw PasswordRestoreValidationException(
                "Restore record frame exceeds ${PasswordRestoreLimits.MAX_FRAME_LENGTH} bytes"
            )
        }
        val out = ByteArray(frameLength)
        out[0] = PasswordRestoreLimits.PROTOCOL_VERSION.toByte()
        out[1] = PasswordRestoreOpcodes.RECORD.toByte()
        out[2] = (slot and 0xFF).toByte()
        out[3] = ((slot shr 8) and 0xFF).toByte()
        out[4] = blob.size.toByte()
        System.arraycopy(blob, 0, out, PasswordRestoreLimits.RECORD_HEADER_LENGTH, blob.size)
        return out
    }

    fun encodeCommit(revision: ULong): ByteArray {
        if (revision == ULong.MAX_VALUE) {
            throw PasswordRestoreValidationException("Local revision cannot be UINT64_MAX")
        }
        val out = ByteArray(PasswordRestoreLimits.COMMIT_LENGTH)
        out[0] = PasswordRestoreLimits.PROTOCOL_VERSION.toByte()
        out[1] = PasswordRestoreOpcodes.COMMIT.toByte()
        val revisionBytes = VaultRevisionCodec.encodeUInt64LE(revision)
        System.arraycopy(revisionBytes, 0, out, 2, 8)
        revisionBytes.fill(0)
        return out
    }

    fun encodeAbort(): ByteArray = byteArrayOf(
        PasswordRestoreLimits.PROTOCOL_VERSION.toByte(),
        PasswordRestoreOpcodes.ABORT.toByte()
    )
}

data class PasswordRestoreResult(
    val version: Int,
    val opcode: Int,
    val status: PasswordRestoreStatus,
    val value: Int
) {
    val isOk: Boolean get() = status == PasswordRestoreStatus.OK
}

sealed interface PasswordRestoreParseResult {
    data class Parsed(val result: PasswordRestoreResult) : PasswordRestoreParseResult
    data class Invalid(val message: String) : PasswordRestoreParseResult
}

/**
 * Parses the 8-byte E105 result:
 * [version=1, opcode echo, status, 0, value_lo, value_hi, 0, 0].
 * Unknown statuses, wrong lengths/versions/opcodes and nonzero reserved bytes
 * are protocol errors, never success.
 */
object PasswordRestoreResultParser {
    fun parse(bytes: ByteArray, expectedOpcode: Int): PasswordRestoreParseResult {
        if (!PasswordRestoreOpcodes.isSupported(expectedOpcode)) {
            return PasswordRestoreParseResult.Invalid(
                "Unsupported restore expected opcode: $expectedOpcode"
            )
        }
        if (bytes.size != PasswordRestoreLimits.RESULT_LENGTH) {
            return PasswordRestoreParseResult.Invalid(
                "Invalid restore result length: ${bytes.size}"
            )
        }
        val version = bytes[0].toInt() and 0xFF
        if (version != PasswordRestoreLimits.PROTOCOL_VERSION) {
            return PasswordRestoreParseResult.Invalid(
                "Unsupported restore result version: $version"
            )
        }
        val opcode = bytes[1].toInt() and 0xFF
        if (opcode != expectedOpcode) {
            return PasswordRestoreParseResult.Invalid(
                "Restore result opcode mismatch: expected $expectedOpcode, found $opcode"
            )
        }
        val statusCode = bytes[2].toInt() and 0xFF
        val status = PasswordRestoreStatus.fromCode(statusCode)
            ?: return PasswordRestoreParseResult.Invalid(
                "Unknown restore status: $statusCode"
            )
        if ((bytes[3].toInt() and 0xFF) != 0) {
            return PasswordRestoreParseResult.Invalid("Invalid restore result reserved byte 3")
        }
        if ((bytes[6].toInt() and 0xFF) != 0) {
            return PasswordRestoreParseResult.Invalid("Invalid restore result reserved byte 6")
        }
        if ((bytes[7].toInt() and 0xFF) != 0) {
            return PasswordRestoreParseResult.Invalid("Invalid restore result reserved byte 7")
        }
        val value = (bytes[4].toInt() and 0xFF) or
            ((bytes[5].toInt() and 0xFF) shl 8)
        return PasswordRestoreParseResult.Parsed(
            PasswordRestoreResult(
                version = version,
                opcode = opcode,
                status = status,
                value = value
            )
        )
    }
}

enum class PasswordRestoreStage {
    VALIDATION,
    BEGIN,
    META,
    RECORD,
    COMMIT,
    TRANSPORT
}

sealed class PasswordRestoreException(message: String) : Exception(message) {
    class Unsupported(
        message: String = "Firmware does not support password vault restore"
    ) : PasswordRestoreException(message)

    class Disconnected(
        message: String = "Keyboard is not connected"
    ) : PasswordRestoreException(message)

    class MtuTooSmall(message: String) : PasswordRestoreException(message)

    class Timeout(
        message: String = "Bluetooth operation timed out"
    ) : PasswordRestoreException(message)

    class TransportFailure(
        message: String = "Bluetooth operation failed",
        val status: Int? = null
    ) : PasswordRestoreException(message)

    class Cancelled(
        message: String = "Password restore cancelled"
    ) : PasswordRestoreException(message)
}

internal fun PasswordAdminException.toPasswordRestoreException(): PasswordRestoreException {
    return when (this) {
        is PasswordAdminException.Unsupported -> PasswordRestoreException.Unsupported(
            message ?: "Firmware does not support password vault restore"
        )
        is PasswordAdminException.Disconnected -> PasswordRestoreException.Disconnected(
            message ?: "Keyboard is not connected"
        )
        is PasswordAdminException.MtuTooSmall -> PasswordRestoreException.MtuTooSmall(
            message ?: "Bluetooth MTU is too small for password restore"
        )
        is PasswordAdminException.Timeout -> PasswordRestoreException.Timeout(
            message ?: "Password restore timed out"
        )
        is PasswordAdminException.TransportFailure -> PasswordRestoreException.TransportFailure(
            message = message ?: "Bluetooth operation failed",
            status = status
        )
        is PasswordAdminException.Cancelled -> PasswordRestoreException.Cancelled(
            message ?: "Password restore cancelled"
        )
    }
}

interface PasswordRestoreTransport {
    suspend fun writeCommand(frame: ByteArray)
    suspend fun readResult(): ByteArray
}

data class PasswordRestoreRequest(
    val revision: ULong,
    val meta: VaultMeta,
    val records: List<VaultRecord>,
    val keyboardRevision: ULong? = null
)

sealed interface PasswordRestoreOutcome {
    data class Committed(
        val count: Int,
        val revision: ULong
    ) : PasswordRestoreOutcome

    data class Failed(
        val stage: PasswordRestoreStage,
        val status: PasswordRestoreStatus?,
        val message: String,
        val requiresRefresh: Boolean,
        val transportError: Boolean = false
    ) : PasswordRestoreOutcome

    data class Unsupported(val message: String) : PasswordRestoreOutcome

    data class Cancelled(
        val message: String,
        val stage: PasswordRestoreStage = PasswordRestoreStage.TRANSPORT
    ) : PasswordRestoreOutcome
}

/**
 * Executes BEGIN -> META -> RECORD(0..count-1) -> COMMIT over an injectable
 * transport. Commands are serialized; writes are never retried. Any failure,
 * malformed result, non-OK status or cancellation stops immediately and makes
 * a best-effort ABORT attempt (ABORT failure never masks the original error).
 * Coroutine cancellation still attempts ABORT under NonCancellable and then
 * rethrows; transport-level PasswordRestoreException.Cancelled returns a typed
 * Cancelled outcome after the best-effort ABORT. Temporary frame buffers are
 * zeroed after use. No frame/blob/name/secret contents are logged.
 */
class PasswordRestoreClient(
    private val transport: PasswordRestoreTransport
) {
    private val operationMutex = Mutex()

    suspend fun restore(request: PasswordRestoreRequest): PasswordRestoreOutcome {
        validateRequest(request)?.let { message ->
            return PasswordRestoreOutcome.Failed(
                stage = PasswordRestoreStage.VALIDATION,
                status = null,
                message = message,
                requiresRefresh = false
            )
        }
        return operationMutex.withLock {
            executeLocked(request)
        }
    }

    private fun validateRequest(request: PasswordRestoreRequest): String? {
        if (request.records.size > PasswordRestoreLimits.MAX_RECORDS) {
            return "Backup contains more than ${PasswordRestoreLimits.MAX_RECORDS} records"
        }
        if (request.revision == 0UL) {
            return "Local revision must be greater than 0 to restore the keyboard"
        }
        if (request.revision == ULong.MAX_VALUE) {
            return "Local revision cannot be UINT64_MAX"
        }
        val keyboardRevision = request.keyboardRevision
        if (keyboardRevision != null && request.revision <= keyboardRevision) {
            return "Local revision ${request.revision} must be newer than keyboard revision " +
                "$keyboardRevision"
        }
        if (request.meta.raw.size != PasswordVaultLimits.META_LENGTH) {
            return "Invalid vault metadata length: ${request.meta.raw.size}"
        }
        try {
            VaultMetaParser.parse(request.meta.raw)
        } catch (e: VaultFormatException) {
            return "Invalid vault metadata"
        }
        for (record in request.records) {
            if (record.rawRecord.size !in PasswordRestoreLimits.RECORD_BLOB_MIN_LENGTH..
                PasswordRestoreLimits.RECORD_BLOB_MAX_LENGTH
            ) {
                return "Invalid record blob length: ${record.rawRecord.size}"
            }
        }
        try {
            PasswordBackupJson.validatePayloadInputs(request.meta, request.records)
        } catch (e: IllegalArgumentException) {
            return "Invalid backup payload"
        }
        if (PasswordNameRules.duplicateCanonicalKeys(request.records.map { it.name }).isNotEmpty()) {
            return "Backup contains duplicate record names"
        }
        return null
    }

    private sealed interface StepOutcome {
        data class Ok(val result: PasswordRestoreResult) : StepOutcome
        data class Failed(val outcome: PasswordRestoreOutcome) : StepOutcome
    }

    private suspend fun executeLocked(request: PasswordRestoreRequest): PasswordRestoreOutcome {
        // True once any BEGIN/META/RECORD/COMMIT write has reached the transport
        // or a write attempt could have reached the wire; pre-wire validation,
        // encoding and Unsupported/Disconnected/MtuTooSmall failures never set it.
        var abortEligible = false

        suspend fun bestEffortAbort() {
            if (!abortEligible) return
            withContext(NonCancellable) {
                var abortFrame: ByteArray? = null
                var abortResult: ByteArray? = null
                try {
                    abortFrame = PasswordRestoreEncoder.encodeAbort()
                    try {
                        transport.writeCommand(abortFrame)
                    } catch (_: Throwable) {
                        // Best effort only; never mask the original failure.
                        return@withContext
                    }
                    try {
                        // The firmware answers every command, including ABORT,
                        // with one 8-byte E105 result. Read and parse/ignore it
                        // so the characteristic stays in sync for later commands.
                        abortResult = transport.readResult()
                        PasswordRestoreResultParser.parse(
                            abortResult,
                            PasswordRestoreOpcodes.ABORT
                        )
                    } catch (_: Throwable) {
                        // Best effort only; never mask the original failure.
                    }
                } catch (_: Throwable) {
                    // Best effort only.
                } finally {
                    abortFrame?.fill(0)
                    abortResult?.fill(0)
                }
            }
        }

        suspend fun runStep(
            stage: PasswordRestoreStage,
            opcode: Int,
            encode: () -> ByteArray,
            expectedValue: Int
        ): StepOutcome {
            var frame: ByteArray? = null
            try {
                frame = try {
                    encode()
                } catch (e: PasswordRestoreValidationException) {
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Failed(
                            stage = stage,
                            status = null,
                            message = e.message ?: "Invalid restore frame",
                            requiresRefresh = false
                        )
                    )
                }
                try {
                    transport.writeCommand(frame)
                    abortEligible = true
                } catch (e: CancellationException) {
                    abortEligible = true
                    throw e
                } catch (e: PasswordRestoreException.Unsupported) {
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Unsupported(
                            e.message ?: "Firmware does not support password vault restore"
                        )
                    )
                } catch (e: PasswordRestoreException.Disconnected) {
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Failed(
                            stage = stage,
                            status = null,
                            message = e.message ?: "Keyboard is not connected",
                            requiresRefresh = false,
                            transportError = true
                        )
                    )
                } catch (e: PasswordRestoreException.MtuTooSmall) {
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Failed(
                            stage = stage,
                            status = null,
                            message = e.message ?: "Bluetooth MTU is too small for restore",
                            requiresRefresh = false,
                            transportError = true
                        )
                    )
                } catch (e: PasswordRestoreException.Cancelled) {
                    abortEligible = true
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Cancelled(
                            e.message ?: "Password restore cancelled",
                            stage
                        )
                    )
                } catch (e: PasswordRestoreException.Timeout) {
                    abortEligible = true
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Failed(
                            stage = stage,
                            status = null,
                            message = "Restore outcome unknown: ${e.message ?: "timeout"}. " +
                                PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + ".",
                            requiresRefresh = true,
                            transportError = true
                        )
                    )
                } catch (e: PasswordRestoreException.TransportFailure) {
                    abortEligible = true
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Failed(
                            stage = stage,
                            status = null,
                            message = "Restore outcome unknown: " +
                                "${e.message ?: "Bluetooth write failed"}. " +
                                PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + ".",
                            requiresRefresh = true,
                            transportError = true
                        )
                    )
                } catch (e: Exception) {
                    abortEligible = true
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Failed(
                            stage = stage,
                            status = null,
                            message = "Restore outcome unknown: ${e.javaClass.simpleName}. " +
                                PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + ".",
                            requiresRefresh = true,
                            transportError = true
                        )
                    )
                }

                val resultBytes = try {
                    transport.readResult()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: PasswordRestoreException.Cancelled) {
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Cancelled(
                            e.message ?: "Password restore cancelled",
                            stage
                        )
                    )
                } catch (e: PasswordRestoreException) {
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Failed(
                            stage = stage,
                            status = null,
                            message = "Result read failed: ${e.message ?: "Bluetooth error"}. " +
                                "Restore outcome unknown; " +
                                PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + ".",
                            requiresRefresh = true,
                            transportError = true
                        )
                    )
                } catch (e: Exception) {
                    return StepOutcome.Failed(
                        PasswordRestoreOutcome.Failed(
                            stage = stage,
                            status = null,
                            message = "Result read failed: ${e.javaClass.simpleName}. " +
                                "Restore outcome unknown; " +
                                PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + ".",
                            requiresRefresh = true,
                            transportError = true
                        )
                    )
                }

                val parsed = PasswordRestoreResultParser.parse(resultBytes, opcode)
                resultBytes.fill(0)
                return when (parsed) {
                    is PasswordRestoreParseResult.Invalid -> StepOutcome.Failed(
                        PasswordRestoreOutcome.Failed(
                            stage = stage,
                            status = null,
                            message = "Invalid restore result: ${parsed.message}. " +
                                "Restore outcome unknown; " +
                                PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + ".",
                            requiresRefresh = true,
                            transportError = true
                        )
                    )
                    is PasswordRestoreParseResult.Parsed -> {
                        val result = parsed.result
                        when {
                            result.status != PasswordRestoreStatus.OK -> StepOutcome.Failed(
                                PasswordRestoreOutcome.Failed(
                                    stage = stage,
                                    status = result.status,
                                    message = PasswordRestoreMessages.describe(result.status),
                                    requiresRefresh = false
                                )
                            )
                            result.value != expectedValue -> StepOutcome.Failed(
                                PasswordRestoreOutcome.Failed(
                                    stage = stage,
                                    status = result.status,
                                    message = "Unexpected restore result value ${result.value} at " +
                                        "$stage (expected $expectedValue)",
                                    requiresRefresh = true
                                )
                            )
                            else -> StepOutcome.Ok(result)
                        }
                    }
                }
            } finally {
                frame?.fill(0)
            }
        }

        suspend fun fail(outcome: PasswordRestoreOutcome): PasswordRestoreOutcome {
            bestEffortAbort()
            return outcome
        }

        try {
            val count = request.records.size
            when (val begin = runStep(
                stage = PasswordRestoreStage.BEGIN,
                opcode = PasswordRestoreOpcodes.BEGIN,
                encode = { PasswordRestoreEncoder.encodeBegin(count, request.revision) },
                expectedValue = 0
            )) {
                is StepOutcome.Ok -> Unit
                is StepOutcome.Failed -> return fail(begin.outcome)
            }

            when (val meta = runStep(
                stage = PasswordRestoreStage.META,
                opcode = PasswordRestoreOpcodes.META,
                encode = { PasswordRestoreEncoder.encodeMeta(request.meta) },
                expectedValue = 0
            )) {
                is StepOutcome.Ok -> Unit
                is StepOutcome.Failed -> return fail(meta.outcome)
            }

            for (slot in request.records.indices) {
                val record = request.records[slot]
                when (val step = runStep(
                    stage = PasswordRestoreStage.RECORD,
                    opcode = PasswordRestoreOpcodes.RECORD,
                    encode = {
                        PasswordRestoreEncoder.encodeRecord(slot, record.rawRecord, count)
                    },
                    expectedValue = slot + 1
                )) {
                    is StepOutcome.Ok -> Unit
                    is StepOutcome.Failed -> return fail(step.outcome)
                }
            }

            when (val commit = runStep(
                stage = PasswordRestoreStage.COMMIT,
                opcode = PasswordRestoreOpcodes.COMMIT,
                encode = { PasswordRestoreEncoder.encodeCommit(request.revision) },
                expectedValue = count
            )) {
                is StepOutcome.Ok -> Unit
                is StepOutcome.Failed -> return fail(commit.outcome)
            }

            return PasswordRestoreOutcome.Committed(count = count, revision = request.revision)
        } catch (e: CancellationException) {
            bestEffortAbort()
            throw e
        }
    }
}

/** Confirmation snapshot captured before any restore BLE write. */
data class RestoreKeyboardConfirmation(
    val address: String,
    val entry: VaultCacheEntry,
    val keyboardRevision: ULong?,
    val deviceName: String
) {
    val localRevision: ULong get() = entry.localRevision

    fun warningText(): String {
        val keyboardVersion = keyboardRevision?.let { "keyboard version $it" }
            ?: "no keyboard vault"
        return "This replaces the password vault on \"$deviceName\". " +
            "The next unlock uses the backup's local password. " +
            "Device state: $keyboardVersion; local backup version: $localRevision " +
            "(local revision must be newer than the keyboard version)."
    }
}

sealed interface PasswordRestoreNotice {
    val message: String
    val detail: String?
    val isError: Boolean
    val requestRefresh: Boolean

    data class Committed(
        override val message: String,
        override val detail: String? = null,
        override val requestRefresh: Boolean = false
    ) : PasswordRestoreNotice {
        override val isError: Boolean get() = false
    }

    data class Rejected(
        override val message: String,
        override val detail: String? = null,
        override val requestRefresh: Boolean = false
    ) : PasswordRestoreNotice {
        override val isError: Boolean get() = true
    }
}

object PasswordRestoreFlow {
    fun requiresRefresh(
        snapshot: PasswordVaultSyncSnapshot,
        managementRequiresRefresh: Boolean
    ): Boolean = snapshot.restoreRequiresRefresh || managementRequiresRefresh

    fun refreshRequiredMessage(): String = PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE

    fun outcomeRequiresRefresh(outcome: PasswordRestoreOutcome): Boolean {
        return outcome is PasswordRestoreOutcome.Cancelled ||
            (outcome is PasswordRestoreOutcome.Failed && outcome.requiresRefresh)
    }

    fun acceptedRevision(outcome: PasswordRestoreOutcome): ULong? {
        return (outcome as? PasswordRestoreOutcome.Committed)?.revision
    }

    fun buildConfirmation(
        snapshot: PasswordVaultSyncSnapshot,
        currentAddress: String?,
        deviceName: String,
        managementRequiresRefresh: Boolean = false
    ): RestoreKeyboardConfirmation? {
        if (!snapshot.restorePortAvailable || snapshot.restoreRequiresRefresh) return null
        if (managementRequiresRefresh) return null
        if (snapshot.loading || snapshot.busy || snapshot.exporting) return null
        val address = VaultCacheAddress.normalize(currentAddress) ?: return null
        if (snapshot.address != address) return null
        val entry = snapshot.cacheEntry ?: return null
        val resolution = PasswordVaultSyncResolver.restoreKeyboardFromLocal(
            input = snapshot.engineInput,
            explicitConfirmation = true
        )
        if (resolution !is VaultSyncResolution.RestoreKeyboardFromLocal) return null
        if (resolution.entry != entry) return null
        return RestoreKeyboardConfirmation(
            address = address,
            entry = entry,
            keyboardRevision = resolution.keyboardRevision,
            deviceName = deviceName
        )
    }

    fun isValid(
        confirmation: RestoreKeyboardConfirmation?,
        snapshot: PasswordVaultSyncSnapshot,
        currentAddress: String?,
        managementBusy: Boolean,
        exporting: Boolean,
        managementRequiresRefresh: Boolean = false
    ): Boolean {
        if (confirmation == null) return false
        return onStateChanged(
            confirmation = confirmation,
            snapshot = snapshot,
            currentAddress = currentAddress,
            managementBusy = managementBusy,
            managementRequiresRefresh = managementRequiresRefresh,
            exporting = exporting
        ) == confirmation
    }

    fun onTargetChanged(
        confirmation: RestoreKeyboardConfirmation?,
        newAddress: String?
    ): RestoreKeyboardConfirmation? {
        if (confirmation == null) return null
        return if (confirmation.address == VaultCacheAddress.normalize(newAddress)) {
            confirmation
        } else {
            null
        }
    }

    fun onDisconnected(confirmation: RestoreKeyboardConfirmation?): RestoreKeyboardConfirmation? =
        null

    fun onBusyChanged(
        confirmation: RestoreKeyboardConfirmation?,
        busy: Boolean
    ): RestoreKeyboardConfirmation? = if (busy) null else confirmation

    /**
     * Proactive confirmation invalidation for every production state change:
     * target/address, disconnect, busy/loading/export/management/refresh
     * gating, restore-port availability, cache content or decision changes.
     */
    fun onStateChanged(
        confirmation: RestoreKeyboardConfirmation?,
        snapshot: PasswordVaultSyncSnapshot,
        currentAddress: String?,
        managementBusy: Boolean,
        managementRequiresRefresh: Boolean,
        exporting: Boolean
    ): RestoreKeyboardConfirmation? {
        if (confirmation == null) return null
        var result = onTargetChanged(confirmation, currentAddress)
        if (result != null && snapshot.keyboard is KeyboardSyncState.Disconnected) {
            result = onDisconnected(result)
        }
        result = onBusyChanged(
            confirmation = result,
            busy = snapshot.loading || snapshot.busy || snapshot.exporting ||
                managementBusy || managementRequiresRefresh || exporting
        )
        if (result == null) return null
        if (!snapshot.restorePortAvailable || snapshot.restoreRequiresRefresh) return null
        val address = VaultCacheAddress.normalize(currentAddress) ?: return null
        if (snapshot.address != address || result.address != address) return null
        if (snapshot.cache != VaultCacheReadResult.Loaded(result.entry)) return null
        val resolution = PasswordVaultSyncResolver.restoreKeyboardFromLocal(
            input = snapshot.engineInput,
            explicitConfirmation = true
        )
        return if (resolution == VaultSyncResolution.RestoreKeyboardFromLocal(
                entry = result.entry,
                keyboardRevision = result.keyboardRevision
            )
        ) {
            result
        } else {
            null
        }
    }

    fun noticeForOutcome(
        outcome: PasswordRestoreOutcome,
        confirmation: RestoreKeyboardConfirmation,
        refreshSucceeded: Boolean
    ): PasswordRestoreNotice {
        val priorLabel = confirmation.keyboardRevision?.let { "keyboard version $it" }
            ?: "no keyboard vault"
        return when (outcome) {
            is PasswordRestoreOutcome.Committed -> {
                val base = "Keyboard restored to local version ${outcome.revision} " +
                    "(${outcome.count} records); previous state was $priorLabel."
                if (refreshSucceeded) {
                    PasswordRestoreNotice.Committed(message = base)
                } else {
                    PasswordRestoreNotice.Committed(
                        message = base,
                        detail = "Restoring succeeded, but refreshing the password list from " +
                            "the keyboard failed. Tap Refresh to reload.",
                        requestRefresh = true
                    )
                }
            }
            is PasswordRestoreOutcome.Unsupported -> PasswordRestoreNotice.Rejected(
                message = outcome.message,
                detail = "The local cache and pending state were kept unchanged."
            )
            is PasswordRestoreOutcome.Cancelled -> PasswordRestoreNotice.Rejected(
                message = "Restore outcome unknown: ${outcome.message}",
                detail = "The restore was cancelled after starting; the keyboard may have " +
                    "committed the restore or kept its old vault. The local cache and pending " +
                    "state are unchanged. " +
                    PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + ".",
                requestRefresh = true
            )
            is PasswordRestoreOutcome.Failed -> {
                if (outcome.requiresRefresh) {
                    val unknownMessage = if (outcome.message.contains(
                            "unknown",
                            ignoreCase = true
                        )
                    ) {
                        outcome.message
                    } else {
                        "Restore outcome unknown: ${outcome.message}"
                    }
                    return PasswordRestoreNotice.Rejected(
                        message = unknownMessage,
                        detail = "The keyboard may have committed the restore or kept its old " +
                            "vault; the local cache and pending state are unchanged. " +
                            PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + ".",
                        requestRefresh = true
                    )
                }
                val prefix = when (outcome.status) {
                    PasswordRestoreStatus.REVISION_STALE ->
                        "Restore rejected: the keyboard is newer than or equal to local " +
                            "version ${confirmation.localRevision}. Refresh to compare revisions."
                    PasswordRestoreStatus.REVISION_REQUIRED ->
                        "Restore rejected: the keyboard requires a vault revision."
                    PasswordRestoreStatus.FULL ->
                        "Restore rejected: the keyboard password vault is full."
                    PasswordRestoreStatus.BUSY ->
                        "Restore rejected: the keyboard is busy. Refresh before retrying."
                    PasswordRestoreStatus.NOT_ACTIVE ->
                        "Restore rejected: the staging session is no longer active. " +
                            "Refresh before retrying."
                    PasswordRestoreStatus.SEQUENCE ->
                        "Restore rejected: record sequence mismatch. Refresh before retrying."
                    PasswordRestoreStatus.INCOMPLETE ->
                        "Restore rejected: restore commit was incomplete. Refresh before retrying."
                    PasswordRestoreStatus.INTERNAL ->
                        "Restore failed on the keyboard (internal error). Refresh before retrying."
                    PasswordRestoreStatus.INVALID_ARG ->
                        "Restore rejected: the keyboard reported an invalid request."
                    PasswordRestoreStatus.OK -> outcome.message
                    null -> outcome.message
                }
                val detailParts = mutableListOf<String>()
                detailParts.add("The keyboard kept its old vault; local cache and pending state are unchanged.")
                if (outcome.status != null &&
                    outcome.status != PasswordRestoreStatus.REVISION_STALE
                ) {
                    detailParts.add(
                        PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + "."
                    )
                }
                PasswordRestoreNotice.Rejected(
                    message = prefix,
                    detail = detailParts.joinToString(" "),
                    requestRefresh = outcome.status == PasswordRestoreStatus.REVISION_STALE ||
                        outcome.status == PasswordRestoreStatus.INTERNAL ||
                        outcome.status == PasswordRestoreStatus.BUSY
                )
            }
        }
    }
}
