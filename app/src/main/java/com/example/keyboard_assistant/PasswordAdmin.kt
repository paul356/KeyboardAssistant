// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Wire-format constants for the encrypted name-keyed password administration
 * characteristics 0xE104 (write-only command) and 0xE105 (read-only result).
 */
object PasswordAdminLimits {
    const val PROTOCOL_VERSION = 1
    const val HEADER_LENGTH = 10
    const val MAX_FRAME_LENGTH = 168
    const val RESULT_LENGTH = 8
    const val MODE_GENERATE = 0
    const val MODE_MANUAL = 1
    const val GEN_LEN_MIN = 8
    const val GEN_LEN_MAX = 64
    const val GEN_LEN_DEFAULT = 16
    const val SECRET_MIN_LENGTH = 8
    const val SECRET_MAX_LENGTH = 64
    const val LOCAL_MIN_LENGTH = 8
    const val LOCAL_MAX_LENGTH = 64
    const val CHARSET_MASK_MAX = 0x0F
}

/** Supported administration opcodes. There is intentionally no INPUT/typing opcode. */
object PasswordAdminOpcodes {
    const val SETUP = 1
    const val ADD = 2
    const val UPDATE = 3
    const val DELETE = 4
    val ALL: Set<Int> = setOf(SETUP, ADD, UPDATE, DELETE)
    fun isSupported(opcode: Int): Boolean = opcode in ALL
}

object PasswordAdminFlags {
    const val RENAME = 1
    const val REPLACE_PASSWORD = 2
    const val VALID_MASK = RENAME or REPLACE_PASSWORD
}

object PasswordCharsetBits {
    const val UPPERCASE = 1
    const val LOWERCASE = 2
    const val DIGITS = 4
    const val SYMBOLS = 8
    const val ALL = 15
    val OPTIONS: List<Pair<Int, String>> = listOf(
        UPPERCASE to "Uppercase (A-Z)",
        LOWERCASE to "Lowercase (a-z)",
        DIGITS to "Digits (0-9)",
        SYMBOLS to "Symbols (!@#$...)"
    )
    fun isValidMask(mask: Int): Boolean = mask in 1..ALL
}

enum class PasswordSecretError(val message: String) {
    LENGTH("Must be 8–64 printable ASCII characters without spaces"),
    INVALID_CHARACTER("Must be 8–64 printable ASCII characters without spaces")
}

/** Local passwords and manual secrets: 8–64 printable ASCII bytes, no spaces. */
object PasswordSecretRules {
    const val MIN_LENGTH = PasswordAdminLimits.SECRET_MIN_LENGTH
    const val MAX_LENGTH = PasswordAdminLimits.SECRET_MAX_LENGTH

    fun validate(input: String): PasswordSecretError? {
        val bytes = input.toByteArray(Charsets.UTF_8)
        return validateBytes(bytes)
    }

    fun validateBytes(bytes: ByteArray): PasswordSecretError? {
        if (bytes.size !in MIN_LENGTH..MAX_LENGTH) return PasswordSecretError.LENGTH
        for (b in bytes) {
            val code = b.toInt() and 0xFF
            if (code !in 0x21..0x7E) return PasswordSecretError.INVALID_CHARACTER
        }
        return null
    }

    /** Returns a fresh ASCII byte array, or null if [input] is invalid. */
    fun toAsciiBytes(input: String): ByteArray? {
        if (validate(input) != null) return null
        return input.toByteArray(Charsets.US_ASCII)
    }
}

object PasswordGenerationRules {
    const val MIN_LENGTH = PasswordAdminLimits.GEN_LEN_MIN
    const val MAX_LENGTH = PasswordAdminLimits.GEN_LEN_MAX
    const val DEFAULT_LENGTH = PasswordAdminLimits.GEN_LEN_DEFAULT

    fun isValidLength(length: Int): Boolean = length in MIN_LENGTH..MAX_LENGTH
}

data class CharsetToggleResult(val mask: Int, val rejectedLast: Boolean)

object PasswordCharsetSelection {
    const val LAST_SET_MESSAGE = "At least one character set must remain selected"

    /**
     * Toggles one character-set bit. Clearing the final checked set is rejected
     * and leaves the mask (and checkbox) unchanged.
     */
    fun toggle(mask: Int, bit: Int, checked: Boolean): CharsetToggleResult {
        require(bit == PasswordCharsetBits.UPPERCASE ||
            bit == PasswordCharsetBits.LOWERCASE ||
            bit == PasswordCharsetBits.DIGITS ||
            bit == PasswordCharsetBits.SYMBOLS
        ) { "Invalid character set bit: $bit" }
        val current = mask and PasswordCharsetBits.ALL
        if (checked) {
            return CharsetToggleResult(current or bit, rejectedLast = false)
        }
        val next = current and bit.inv()
        if (next == 0) {
            return CharsetToggleResult(current, rejectedLast = true)
        }
        return CharsetToggleResult(next, rejectedLast = false)
    }
}

enum class PasswordAdminValidationError(val message: String) {
    UNSUPPORTED_OPCODE("Unsupported password command"),
    INVALID_FLAGS("Invalid command flags"),
    INVALID_MODE("Invalid password mode"),
    INVALID_CHARSET_MASK("Select at least one character set"),
    INVALID_GENERATION_LENGTH("Generated password length must be 8–64"),
    INVALID_LOCAL_PASSWORD("Local password must be 8–64 printable ASCII characters without spaces"),
    INVALID_TARGET_NAME("Target record name must be 1–15 printable ASCII characters"),
    INVALID_NEW_NAME("Record name must be 1–15 printable ASCII characters"),
    RESERVED_NAME("Name 'meta' is reserved"),
    DUPLICATE_NAME("Name already exists"),
    AMBIGUOUS_TARGET_NAME("Multiple records share this name"),
    INVALID_SECRET("Password must be 8–64 printable ASCII characters without spaces"),
    NOTHING_TO_UPDATE("Choose a new name or replace the password"),
    FRAME_TOO_LARGE("Password command frame exceeds 168 bytes"),
    LENGTH_FIELD_OVERFLOW("Command field length exceeds 255 bytes"),
    UNEXPECTED_FIELD("Unexpected field for this command"),
    INVALID_FIELD_VALUES("Field values are inconsistent with this command")
}

class PasswordAdminValidationException(
    val error: PasswordAdminValidationError
) : Exception(error.message)

/**
 * Pure admin command model. Secrets are byte arrays so callers can zero them.
 * Header fields map directly to the 10-byte E104 command frame.
 */
data class PasswordAdminRequest(
    val opcode: Int,
    val flags: Int = 0,
    val mode: Int = PasswordAdminLimits.MODE_GENERATE,
    val charsetMask: Int = 0,
    val genLen: Int = 0,
    val localPassword: ByteArray = ByteArray(0),
    val targetName: String = "",
    val newName: String = "",
    val secret: ByteArray = ByteArray(0)
) {
    fun clearSecrets() {
        localPassword.fill(0)
        secret.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PasswordAdminRequest) return false
        return opcode == other.opcode &&
            flags == other.flags &&
            mode == other.mode &&
            charsetMask == other.charsetMask &&
            genLen == other.genLen &&
            localPassword.contentEquals(other.localPassword) &&
            targetName == other.targetName &&
            newName == other.newName &&
            secret.contentEquals(other.secret)
    }

    override fun hashCode(): Int {
        var result = opcode
        result = 31 * result + flags
        result = 31 * result + mode
        result = 31 * result + charsetMask
        result = 31 * result + genLen
        result = 31 * result + localPassword.contentHashCode()
        result = 31 * result + targetName.hashCode()
        result = 31 * result + newName.hashCode()
        result = 31 * result + secret.contentHashCode()
        return result
    }

    companion object {
        fun setup(localPassword: ByteArray): PasswordAdminRequest =
            PasswordAdminRequest(
                opcode = PasswordAdminOpcodes.SETUP,
                localPassword = localPassword
            )

        fun addGenerate(
            localPassword: ByteArray,
            newName: String,
            charsetMask: Int,
            genLen: Int
        ): PasswordAdminRequest = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.ADD,
            mode = PasswordAdminLimits.MODE_GENERATE,
            charsetMask = charsetMask,
            genLen = genLen,
            localPassword = localPassword,
            newName = newName
        )

        fun addManual(
            localPassword: ByteArray,
            newName: String,
            secret: ByteArray
        ): PasswordAdminRequest = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.ADD,
            mode = PasswordAdminLimits.MODE_MANUAL,
            localPassword = localPassword,
            newName = newName,
            secret = secret
        )

        fun updateRename(
            localPassword: ByteArray,
            targetName: String,
            newName: String
        ): PasswordAdminRequest = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.UPDATE,
            flags = PasswordAdminFlags.RENAME,
            localPassword = localPassword,
            targetName = targetName,
            newName = newName
        )

        fun updateReplaceGenerate(
            localPassword: ByteArray,
            targetName: String,
            charsetMask: Int,
            genLen: Int
        ): PasswordAdminRequest = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.UPDATE,
            flags = PasswordAdminFlags.REPLACE_PASSWORD,
            mode = PasswordAdminLimits.MODE_GENERATE,
            charsetMask = charsetMask,
            genLen = genLen,
            localPassword = localPassword,
            targetName = targetName
        )

        fun updateReplaceManual(
            localPassword: ByteArray,
            targetName: String,
            secret: ByteArray
        ): PasswordAdminRequest = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.UPDATE,
            flags = PasswordAdminFlags.REPLACE_PASSWORD,
            mode = PasswordAdminLimits.MODE_MANUAL,
            localPassword = localPassword,
            targetName = targetName,
            secret = secret
        )

        fun updateRenameAndGenerate(
            localPassword: ByteArray,
            targetName: String,
            newName: String,
            charsetMask: Int,
            genLen: Int
        ): PasswordAdminRequest = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.UPDATE,
            flags = PasswordAdminFlags.RENAME or PasswordAdminFlags.REPLACE_PASSWORD,
            mode = PasswordAdminLimits.MODE_GENERATE,
            charsetMask = charsetMask,
            genLen = genLen,
            localPassword = localPassword,
            targetName = targetName,
            newName = newName
        )

        fun updateRenameAndManual(
            localPassword: ByteArray,
            targetName: String,
            newName: String,
            secret: ByteArray
        ): PasswordAdminRequest = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.UPDATE,
            flags = PasswordAdminFlags.RENAME or PasswordAdminFlags.REPLACE_PASSWORD,
            mode = PasswordAdminLimits.MODE_MANUAL,
            localPassword = localPassword,
            targetName = targetName,
            newName = newName,
            secret = secret
        )

        fun delete(
            localPassword: ByteArray,
            targetName: String
        ): PasswordAdminRequest = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.DELETE,
            localPassword = localPassword,
            targetName = targetName
        )
    }
}

sealed interface PasswordAdminEncodeResult {
    data class Encoded(val frame: ByteArray) : PasswordAdminEncodeResult
    data class Invalid(val error: PasswordAdminValidationError) : PasswordAdminEncodeResult
}

/**
 * Validates and encodes E104 command frames. Frame layout:
 * [1, opcode, flags, mode, charset_mask, gen_len, local_len, target_len,
 *  new_len, secret_len] + local + target_name + new_name + secret.
 */
object PasswordAdminEncoder {
    fun validate(request: PasswordAdminRequest): PasswordAdminValidationError? {
        if (!PasswordAdminOpcodes.isSupported(request.opcode)) {
            return PasswordAdminValidationError.UNSUPPORTED_OPCODE
        }

        if (!isValidSecret(request.localPassword)) {
            return PasswordAdminValidationError.INVALID_LOCAL_PASSWORD
        }

        var targetDisplay = ""
        var newDisplay = ""
        var hasTarget = false
        var hasNewName = false

        when (request.opcode) {
            PasswordAdminOpcodes.SETUP -> {
                if (request.flags != 0) return PasswordAdminValidationError.INVALID_FLAGS
                if (request.mode != PasswordAdminLimits.MODE_GENERATE) {
                    return PasswordAdminValidationError.INVALID_MODE
                }
                if (request.charsetMask != 0) return PasswordAdminValidationError.INVALID_CHARSET_MASK
                if (request.genLen != 0) return PasswordAdminValidationError.INVALID_GENERATION_LENGTH
                if (request.targetName.isNotEmpty() ||
                    request.newName.isNotEmpty() ||
                    request.secret.isNotEmpty()
                ) {
                    return PasswordAdminValidationError.UNEXPECTED_FIELD
                }
            }
            PasswordAdminOpcodes.ADD -> {
                if (request.flags != 0) return PasswordAdminValidationError.INVALID_FLAGS
                if (request.targetName.isNotEmpty()) return PasswordAdminValidationError.UNEXPECTED_FIELD
                val newName = validateName(request.newName, isTarget = false)
                if (newName is NameValidationError.Failure) return newName.error
                newDisplay = (newName as NameValidationError.Success).display
                hasNewName = true
                modeAndPasswordError(request)?.let { return it }
            }
            PasswordAdminOpcodes.UPDATE -> {
                if (request.flags !in 1..PasswordAdminFlags.VALID_MASK ||
                    (request.flags and PasswordAdminFlags.VALID_MASK.inv()) != 0
                ) {
                    return PasswordAdminValidationError.INVALID_FLAGS
                }
                val target = validateName(request.targetName, isTarget = true)
                if (target is NameValidationError.Failure) return target.error
                targetDisplay = (target as NameValidationError.Success).display
                hasTarget = true
                val rename = (request.flags and PasswordAdminFlags.RENAME) != 0
                val replace = (request.flags and PasswordAdminFlags.REPLACE_PASSWORD) != 0
                if (rename) {
                    val newName = validateName(request.newName, isTarget = false)
                    if (newName is NameValidationError.Failure) return newName.error
                    newDisplay = (newName as NameValidationError.Success).display
                    hasNewName = true
                } else if (request.newName.isNotEmpty()) {
                    return PasswordAdminValidationError.UNEXPECTED_FIELD
                }
                if (replace) {
                    modeAndPasswordError(request)?.let { return it }
                } else {
                    if (request.mode != PasswordAdminLimits.MODE_GENERATE) {
                        return PasswordAdminValidationError.INVALID_MODE
                    }
                    if (request.charsetMask != 0) return PasswordAdminValidationError.INVALID_CHARSET_MASK
                    if (request.genLen != 0) return PasswordAdminValidationError.INVALID_GENERATION_LENGTH
                    if (request.secret.isNotEmpty()) return PasswordAdminValidationError.UNEXPECTED_FIELD
                }
            }
            PasswordAdminOpcodes.DELETE -> {
                if (request.flags != 0) return PasswordAdminValidationError.INVALID_FLAGS
                if (request.mode != PasswordAdminLimits.MODE_GENERATE) {
                    return PasswordAdminValidationError.INVALID_MODE
                }
                if (request.charsetMask != 0) return PasswordAdminValidationError.INVALID_CHARSET_MASK
                if (request.genLen != 0) return PasswordAdminValidationError.INVALID_GENERATION_LENGTH
                val target = validateName(request.targetName, isTarget = true)
                if (target is NameValidationError.Failure) return target.error
                targetDisplay = (target as NameValidationError.Success).display
                hasTarget = true
                if (request.newName.isNotEmpty() || request.secret.isNotEmpty()) {
                    return PasswordAdminValidationError.UNEXPECTED_FIELD
                }
            }
            else -> return PasswordAdminValidationError.UNSUPPORTED_OPCODE
        }

        val targetBytes = if (hasTarget) targetDisplay.toByteArray(Charsets.US_ASCII) else ByteArray(0)
        val newBytes = if (hasNewName) newDisplay.toByteArray(Charsets.US_ASCII) else ByteArray(0)
        val totalLength = PasswordAdminLimits.HEADER_LENGTH +
            request.localPassword.size +
            targetBytes.size +
            newBytes.size +
            request.secret.size
        val lengths = listOf(
            request.localPassword.size,
            targetBytes.size,
            newBytes.size,
            request.secret.size
        )
        if (lengths.any { it > 255 }) return PasswordAdminValidationError.LENGTH_FIELD_OVERFLOW
        if (totalLength > PasswordAdminLimits.MAX_FRAME_LENGTH) {
            return PasswordAdminValidationError.FRAME_TOO_LARGE
        }
        return null
    }

    fun tryEncode(request: PasswordAdminRequest): PasswordAdminEncodeResult {
        return try {
            PasswordAdminEncodeResult.Encoded(encode(request))
        } catch (e: PasswordAdminValidationException) {
            PasswordAdminEncodeResult.Invalid(e.error)
        }
    }

    fun encode(request: PasswordAdminRequest): ByteArray {
        val error = validate(request)
        if (error != null) throw PasswordAdminValidationException(error)
        val targetDisplay = when (request.opcode) {
            PasswordAdminOpcodes.UPDATE, PasswordAdminOpcodes.DELETE -> {
                (validateName(request.targetName, isTarget = true) as NameValidationError.Success).display
            }
            else -> ""
        }
        val newDisplay = when {
            request.opcode == PasswordAdminOpcodes.ADD -> {
                (validateName(request.newName, isTarget = false) as NameValidationError.Success).display
            }
            request.opcode == PasswordAdminOpcodes.UPDATE &&
                (request.flags and PasswordAdminFlags.RENAME) != 0 -> {
                (validateName(request.newName, isTarget = false) as NameValidationError.Success).display
            }
            else -> ""
        }
        val targetBytes = targetDisplay.toByteArray(Charsets.US_ASCII)
        val newBytes = newDisplay.toByteArray(Charsets.US_ASCII)
        val out = ByteArray(
            PasswordAdminLimits.HEADER_LENGTH +
                request.localPassword.size +
                targetBytes.size +
                newBytes.size +
                request.secret.size
        )
        out[0] = PasswordAdminLimits.PROTOCOL_VERSION.toByte()
        out[1] = request.opcode.toByte()
        out[2] = request.flags.toByte()
        out[3] = request.mode.toByte()
        out[4] = request.charsetMask.toByte()
        out[5] = request.genLen.toByte()
        out[6] = request.localPassword.size.toByte()
        out[7] = targetBytes.size.toByte()
        out[8] = newBytes.size.toByte()
        out[9] = request.secret.size.toByte()
        var pos = PasswordAdminLimits.HEADER_LENGTH
        System.arraycopy(request.localPassword, 0, out, pos, request.localPassword.size)
        pos += request.localPassword.size
        System.arraycopy(targetBytes, 0, out, pos, targetBytes.size)
        pos += targetBytes.size
        System.arraycopy(newBytes, 0, out, pos, newBytes.size)
        pos += newBytes.size
        System.arraycopy(request.secret, 0, out, pos, request.secret.size)
        return out
    }

    private sealed interface NameValidationError {
        data class Success(val display: String) : NameValidationError
        data class Failure(val error: PasswordAdminValidationError) : NameValidationError
    }

    private fun validateName(value: String, isTarget: Boolean): NameValidationError {
        return when (val validation = PasswordNameRules.validate(value)) {
            is PasswordNameValidation.Invalid -> NameValidationError.Failure(
                when (validation.error) {
                    PasswordNameError.RESERVED -> PasswordAdminValidationError.RESERVED_NAME
                    else -> if (isTarget) {
                        PasswordAdminValidationError.INVALID_TARGET_NAME
                    } else {
                        PasswordAdminValidationError.INVALID_NEW_NAME
                    }
                }
            )
            is PasswordNameValidation.Valid -> NameValidationError.Success(validation.display)
        }
    }

    private fun isValidSecret(bytes: ByteArray): Boolean =
        PasswordSecretRules.validateBytes(bytes) == null

    /**
     * Validates the mode/charset/gen_len/secret block for ADD or UPDATE with
     * replace-password enabled.
     */
    private fun modeAndPasswordError(
        request: PasswordAdminRequest
    ): PasswordAdminValidationError? {
        return when (request.mode) {
            PasswordAdminLimits.MODE_GENERATE -> {
                if (!PasswordCharsetBits.isValidMask(request.charsetMask)) {
                    return PasswordAdminValidationError.INVALID_CHARSET_MASK
                }
                if (!PasswordGenerationRules.isValidLength(request.genLen)) {
                    return PasswordAdminValidationError.INVALID_GENERATION_LENGTH
                }
                if (request.secret.isNotEmpty()) {
                    return PasswordAdminValidationError.UNEXPECTED_FIELD
                }
                null
            }
            PasswordAdminLimits.MODE_MANUAL -> {
                if (request.charsetMask != 0) return PasswordAdminValidationError.INVALID_CHARSET_MASK
                if (request.genLen != 0) return PasswordAdminValidationError.INVALID_GENERATION_LENGTH
                if (PasswordSecretRules.validateBytes(request.secret) != null ||
                    request.secret.size !in PasswordSecretRules.MIN_LENGTH..PasswordSecretRules.MAX_LENGTH
                ) {
                    return PasswordAdminValidationError.INVALID_SECRET
                }
                null
            }
            else -> PasswordAdminValidationError.INVALID_MODE
        }
    }
}

enum class PasswordAdminStatus(val code: Int) {
    OK(0),
    INVALID_ARGUMENT(1),
    BAD_AUTH(2),
    LOCKED(3),
    NOT_FOUND(4),
    FULL(5),
    NOT_INITIALIZED(6),
    ALREADY_INITIALIZED(7),
    BUSY(8),
    INTERNAL(9),
    DUPLICATE_NAME(10),
    RESERVED_NAME(11);

    companion object {
        fun fromCode(code: Int): PasswordAdminStatus? = entries.firstOrNull { it.code == code }
    }
}

data class PasswordAdminResult(
    val version: Int,
    val opcode: Int,
    val status: PasswordAdminStatus,
    val lockoutRemainingSeconds: Int
) {
    val isOk: Boolean get() = status == PasswordAdminStatus.OK
}

sealed interface PasswordAdminParseResult {
    data class Parsed(val result: PasswordAdminResult) : PasswordAdminParseResult
    data class Invalid(val message: String) : PasswordAdminParseResult
}

/**
 * Parses the 8-byte E105 result:
 * [version=1, opcode echo, status 0..11, 0, lockout_lo, lockout_hi, 0, 0].
 */
object PasswordAdminResultParser {
    fun parse(bytes: ByteArray, expectedOpcode: Int): PasswordAdminParseResult {
        if (!PasswordAdminOpcodes.isSupported(expectedOpcode)) {
            return PasswordAdminParseResult.Invalid("Unsupported expected opcode: $expectedOpcode")
        }
        if (bytes.size != PasswordAdminLimits.RESULT_LENGTH) {
            return PasswordAdminParseResult.Invalid(
                "Invalid admin result length: ${bytes.size}"
            )
        }
        val version = bytes[0].toInt() and 0xFF
        if (version != PasswordAdminLimits.PROTOCOL_VERSION) {
            return PasswordAdminParseResult.Invalid("Unsupported admin result version: $version")
        }
        val opcode = bytes[1].toInt() and 0xFF
        if (opcode != expectedOpcode) {
            return PasswordAdminParseResult.Invalid(
                "Admin result opcode mismatch: expected $expectedOpcode, found $opcode"
            )
        }
        val statusCode = bytes[2].toInt() and 0xFF
        val status = PasswordAdminStatus.fromCode(statusCode)
            ?: return PasswordAdminParseResult.Invalid("Unknown admin status: $statusCode")
        if ((bytes[3].toInt() and 0xFF) != 0) {
            return PasswordAdminParseResult.Invalid("Invalid admin result reserved byte 3")
        }
        if ((bytes[6].toInt() and 0xFF) != 0) {
            return PasswordAdminParseResult.Invalid("Invalid admin result reserved byte 6")
        }
        if ((bytes[7].toInt() and 0xFF) != 0) {
            return PasswordAdminParseResult.Invalid("Invalid admin result reserved byte 7")
        }
        val lockout = (bytes[4].toInt() and 0xFF) or
            ((bytes[5].toInt() and 0xFF) shl 8)
        return PasswordAdminParseResult.Parsed(
            PasswordAdminResult(
                version = version,
                opcode = opcode,
                status = status,
                lockoutRemainingSeconds = lockout
            )
        )
    }
}

object PasswordAdminMessages {
    const val REFRESH_REQUIRED_MESSAGE = "Refresh the password vault before retrying"

    fun describe(status: PasswordAdminStatus, lockoutRemainingSeconds: Int = 0): String {
        return when (status) {
            PasswordAdminStatus.OK -> "Success"
            PasswordAdminStatus.INVALID_ARGUMENT -> "Invalid request"
            PasswordAdminStatus.BAD_AUTH -> if (lockoutRemainingSeconds > 0) {
                "Incorrect local password. Try again in $lockoutRemainingSeconds s"
            } else {
                "Incorrect local password"
            }
            PasswordAdminStatus.LOCKED -> "Vault is locked. Try again in $lockoutRemainingSeconds s"
            PasswordAdminStatus.NOT_FOUND -> "Record not found"
            PasswordAdminStatus.FULL -> "Password vault is full"
            PasswordAdminStatus.NOT_INITIALIZED -> "Password vault is not initialized"
            PasswordAdminStatus.ALREADY_INITIALIZED -> "Password vault is already initialized"
            PasswordAdminStatus.BUSY -> "Keyboard is busy"
            PasswordAdminStatus.INTERNAL -> "Keyboard internal error"
            PasswordAdminStatus.DUPLICATE_NAME -> "Name already exists"
            PasswordAdminStatus.RESERVED_NAME -> "Name 'meta' is reserved"
        }
    }
}

/**
 * Transport failures for admin commands. Unlike backup reads, E104 writes are
 * never retried because SETUP/ADD/UPDATE/DELETE are non-idempotent and failed
 * authentication attempts count toward the keyboard's shared lockout.
 */
sealed class PasswordAdminException(message: String) : Exception(message) {
    class Unsupported(
        message: String = "Firmware does not support password vault management"
    ) : PasswordAdminException(message)

    class Disconnected(
        message: String = "Keyboard is not connected"
    ) : PasswordAdminException(message)

    class MtuTooSmall(message: String) : PasswordAdminException(message)

    class Timeout(
        message: String = "Bluetooth operation timed out"
    ) : PasswordAdminException(message)

    class TransportFailure(
        message: String = "Bluetooth operation failed",
        val status: Int? = null
    ) : PasswordAdminException(message)

    class Cancelled(
        message: String = "Password operation cancelled"
    ) : PasswordAdminException(message)
}

interface PasswordAdminTransport {
    suspend fun writeCommand(frame: ByteArray)
    suspend fun readResult(): ByteArray
}

sealed interface PasswordAdminOutcome {
    data class Completed(val result: PasswordAdminResult) : PasswordAdminOutcome
    data class Invalid(val error: PasswordAdminValidationError) : PasswordAdminOutcome
    data class Unsupported(val message: String) : PasswordAdminOutcome
    data class TransportError(
        val message: String,
        val requiresRefresh: Boolean
    ) : PasswordAdminOutcome
    data class Cancelled(val message: String) : PasswordAdminOutcome
}

/**
 * Executes one admin command: encode -> single E104 write -> single E105 read
 * -> parse. Never retries a write or result read automatically; callers must
 * refresh before retrying when the outcome is unknown. Commands are serialized
 * and transient secret/frame buffers are zeroed on every exit path.
 */
class PasswordAdminClient(
    private val transport: PasswordAdminTransport
) {
    private val operationMutex = Mutex()

    suspend fun execute(request: PasswordAdminRequest): PasswordAdminOutcome {
        try {
            val encoded = when (val encodeResult = PasswordAdminEncoder.tryEncode(request)) {
                is PasswordAdminEncodeResult.Invalid -> return PasswordAdminOutcome.Invalid(encodeResult.error)
                is PasswordAdminEncodeResult.Encoded -> encodeResult.frame
            }
            return try {
                operationMutex.withLock {
                    executeLocked(request.opcode, encoded)
                }
            } finally {
                encoded.fill(0)
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            request.clearSecrets()
        }
    }

    private suspend fun executeLocked(
        opcode: Int,
        frame: ByteArray
    ): PasswordAdminOutcome {
        try {
            transport.writeCommand(frame)
        } catch (e: PasswordAdminException.Unsupported) {
            return PasswordAdminOutcome.Unsupported(
                e.message ?: "Firmware does not support password vault management"
            )
        } catch (e: PasswordAdminException.Disconnected) {
            return PasswordAdminOutcome.TransportError(
                message = e.message ?: "Keyboard is not connected",
                requiresRefresh = false
            )
        } catch (e: PasswordAdminException.MtuTooSmall) {
            return PasswordAdminOutcome.TransportError(
                message = e.message ?: "Bluetooth MTU is too small for the password command",
                requiresRefresh = false
            )
        } catch (e: PasswordAdminException.Cancelled) {
            return PasswordAdminOutcome.Cancelled(
                e.message ?: "Password operation cancelled"
            )
        } catch (e: PasswordAdminException.Timeout) {
            return PasswordAdminOutcome.TransportError(
                message = "Command outcome unknown: ${e.message ?: "timeout"}. Refresh the vault before retrying.",
                requiresRefresh = true
            )
        } catch (e: PasswordAdminException.TransportFailure) {
            return PasswordAdminOutcome.TransportError(
                message = "Command outcome unknown: ${e.message ?: "Bluetooth write failed"}. Refresh the vault before retrying.",
                requiresRefresh = true
            )
        }

        val resultBytes = try {
            transport.readResult()
        } catch (e: PasswordAdminException.Cancelled) {
            return PasswordAdminOutcome.Cancelled(
                e.message ?: "Password operation cancelled"
            )
        } catch (e: PasswordAdminException) {
            return PasswordAdminOutcome.TransportError(
                message = "Result read failed: ${e.message ?: "Bluetooth error"}. " +
                    "Command outcome unknown; refresh the vault before retrying.",
                requiresRefresh = true
            )
        }

        return when (val parsed = PasswordAdminResultParser.parse(resultBytes, opcode)) {
            is PasswordAdminParseResult.Parsed -> PasswordAdminOutcome.Completed(parsed.result)
            is PasswordAdminParseResult.Invalid -> PasswordAdminOutcome.TransportError(
                message = "Invalid command result: ${parsed.message}. " +
                    "Command outcome unknown; refresh the vault before retrying.",
                requiresRefresh = true
            )
        }
    }
}

/** Pure ATT write-fits-in-one-frame check for E104. */
object PasswordAdminMtu {
    const val ATT_HEADER_BYTES = 3
    const val MIN_MTU = 23

    fun requiredMtu(frameSize: Int): Int = frameSize + ATT_HEADER_BYTES

    fun canWrite(frameSize: Int, negotiatedMtu: Int): Boolean {
        return frameSize in 1..PasswordAdminLimits.MAX_FRAME_LENGTH &&
            negotiatedMtu >= MIN_MTU &&
            frameSize <= negotiatedMtu - ATT_HEADER_BYTES
    }
}
