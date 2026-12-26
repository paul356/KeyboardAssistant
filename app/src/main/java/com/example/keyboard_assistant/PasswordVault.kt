// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

/**
 * Wire-format limits for the ESP32 keyboard password backup characteristics.
 * These are pure Kotlin constants so the codecs are testable on the JVM.
 */
object PasswordVaultLimits {
    const val INDEX_LENGTH = 13
    const val META_LENGTH = 84
    const val RECORD_MIN_LENGTH = 42
    const val RECORD_MAX_LENGTH = 121
    const val ID_MIN = 1
    const val ID_MAX = 99
    const val META_FORMAT_VERSION = 1
    const val RECORD_FORMAT_VERSION = 2
    const val MIN_ITERATIONS = 1000L
    const val MAX_ITERATIONS = 1_000_000L
    const val SALT_LENGTH = 16
    const val WRAPPED_KEY_NONCE_LENGTH = 12
    const val WRAPPED_KEY_LENGTH = 32
    const val TAG_LENGTH = 16
    const val NONCE_LENGTH = 12
    const val NAME_MIN_LENGTH = 1
    const val NAME_MAX_LENGTH = 24
    const val CIPHERTEXT_MIN_LENGTH = 8
    const val CIPHERTEXT_MAX_LENGTH = 64
}

class VaultFormatException(message: String) : Exception(message)

/**
 * Parsed vault metadata blob (selector 0).
 * The raw 84-byte blob is preserved verbatim for backup export.
 */
data class VaultMeta(
    val raw: ByteArray,
    val formatVersion: Int,
    val iterations: Long,
    val salt: ByteArray,
    val wrappedKeyNonce: ByteArray,
    val wrappedKey: ByteArray,
    val tag: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VaultMeta) return false
        return formatVersion == other.formatVersion &&
            iterations == other.iterations &&
            raw.contentEquals(other.raw) &&
            salt.contentEquals(other.salt) &&
            wrappedKeyNonce.contentEquals(other.wrappedKeyNonce) &&
            wrappedKey.contentEquals(other.wrappedKey) &&
            tag.contentEquals(other.tag)
    }

    override fun hashCode(): Int {
        var result = raw.contentHashCode()
        result = 31 * result + formatVersion
        result = 31 * result + iterations.hashCode()
        result = 31 * result + salt.contentHashCode()
        result = 31 * result + wrappedKeyNonce.contentHashCode()
        result = 31 * result + wrappedKey.contentHashCode()
        result = 31 * result + tag.contentHashCode()
        return result
    }
}

/**
 * Parsed v2 record blob. The ciphertext is opaque AES-GCM output; this class
 * never attempts to decrypt it. The raw blob is preserved verbatim for export.
 */
data class VaultRecord(
    val id: Int,
    val name: String,
    val nonce: ByteArray,
    val ciphertext: ByteArray,
    val tag: ByteArray,
    val rawRecord: ByteArray
) {
    /** Size of the encrypted payload (ciphertext + authentication tag). */
    val encryptedPayloadSize: Int get() = ciphertext.size + tag.size

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VaultRecord) return false
        return id == other.id &&
            name == other.name &&
            nonce.contentEquals(other.nonce) &&
            ciphertext.contentEquals(other.ciphertext) &&
            tag.contentEquals(other.tag) &&
            rawRecord.contentEquals(other.rawRecord)
    }

    override fun hashCode(): Int {
        var result = id
        result = 31 * result + name.hashCode()
        result = 31 * result + nonce.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        result = 31 * result + tag.contentHashCode()
        result = 31 * result + rawRecord.contentHashCode()
        return result
    }
}

/**
 * Parses the 13-byte index bitmask: bit (id - 1) represents ID 1..99.
 * Bits 99 and above (byte 12, bits 3..7) are ignored.
 */
object VaultIndexParser {
    fun parse(bytes: ByteArray): List<Int> {
        if (bytes.size != PasswordVaultLimits.INDEX_LENGTH) {
            throw VaultFormatException("Invalid vault index length: ${bytes.size}")
        }
        val ids = ArrayList<Int>()
        for (id in PasswordVaultLimits.ID_MIN..PasswordVaultLimits.ID_MAX) {
            val bitIndex = id - 1
            val byteIndex = bitIndex / 8
            val bit = bitIndex % 8
            if (((bytes[byteIndex].toInt() shr bit) and 1) == 1) {
                ids.add(id)
            }
        }
        return ids
    }
}

/**
 * Parses the 84-byte metadata blob:
 * [0..1]="PM", [2]=version(1), [3]=reserved(0), [4..7]=iterations (u32 LE),
 * [8..23]=salt, [24..35]=wrapped-key nonce, [36..67]=wrapped key, [68..83]=tag.
 */
object VaultMetaParser {
    fun parse(bytes: ByteArray): VaultMeta {
        if (bytes.size != PasswordVaultLimits.META_LENGTH) {
            throw VaultFormatException("Invalid vault metadata length: ${bytes.size}")
        }
        if (bytes[0] != 'P'.code.toByte() || bytes[1] != 'M'.code.toByte()) {
            throw VaultFormatException("Invalid vault metadata magic")
        }
        val version = bytes[2].toInt() and 0xFF
        if (version != PasswordVaultLimits.META_FORMAT_VERSION) {
            throw VaultFormatException("Unsupported vault metadata version: $version")
        }
        val reserved = bytes[3].toInt() and 0xFF
        if (reserved != 0) {
            throw VaultFormatException("Invalid vault metadata reserved byte")
        }
        val iterations = readUInt32LE(bytes, 4)
        if (iterations < PasswordVaultLimits.MIN_ITERATIONS ||
            iterations > PasswordVaultLimits.MAX_ITERATIONS
        ) {
            throw VaultFormatException("Invalid vault metadata iterations: $iterations")
        }
        return VaultMeta(
            raw = bytes.copyOf(),
            formatVersion = version,
            iterations = iterations,
            salt = bytes.copyOfRange(8, 24),
            wrappedKeyNonce = bytes.copyOfRange(24, 36),
            wrappedKey = bytes.copyOfRange(36, 68),
            tag = bytes.copyOfRange(68, 84)
        )
    }

    private fun readUInt32LE(bytes: ByteArray, offset: Int): Long {
        return (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)
    }
}

/**
 * Parses a v2 record blob:
 * [0..1]="PR", [2]=version(2), [3]=record id, [4]=name length (1..24),
 * [5..5+nameLen-1]=printable ASCII name, then 12-byte nonce, ciphertext (8..64),
 * and 16-byte tag. The total length must match exactly.
 */
object VaultRecordParser {
    fun parse(bytes: ByteArray, expectedId: Int): VaultRecord {
        if (expectedId !in PasswordVaultLimits.ID_MIN..PasswordVaultLimits.ID_MAX) {
            throw VaultFormatException("Invalid expected record id: $expectedId")
        }
        if (bytes.size < PasswordVaultLimits.RECORD_MIN_LENGTH ||
            bytes.size > PasswordVaultLimits.RECORD_MAX_LENGTH
        ) {
            throw VaultFormatException("Invalid record length: ${bytes.size}")
        }
        if (bytes[0] != 'P'.code.toByte() || bytes[1] != 'R'.code.toByte()) {
            throw VaultFormatException("Invalid record magic")
        }
        val version = bytes[2].toInt() and 0xFF
        if (version != PasswordVaultLimits.RECORD_FORMAT_VERSION) {
            throw VaultFormatException("Unsupported record version: $version")
        }
        val id = bytes[3].toInt() and 0xFF
        if (id != expectedId) {
            throw VaultFormatException("Record id mismatch: expected $expectedId, found $id")
        }
        val nameLength = bytes[4].toInt() and 0xFF
        if (nameLength !in PasswordVaultLimits.NAME_MIN_LENGTH..PasswordVaultLimits.NAME_MAX_LENGTH) {
            throw VaultFormatException("Invalid record name length: $nameLength")
        }
        val headerLength = 5 + nameLength
        val nameChars = CharArray(nameLength)
        for (i in 0 until nameLength) {
            val value = bytes[5 + i].toInt() and 0xFF
            if (value !in 0x20..0x7E) {
                throw VaultFormatException("Record name contains non-printable byte")
            }
            nameChars[i] = value.toChar()
        }
        val remaining = bytes.size - headerLength
        val minimumRemaining = PasswordVaultLimits.NONCE_LENGTH +
            PasswordVaultLimits.CIPHERTEXT_MIN_LENGTH +
            PasswordVaultLimits.TAG_LENGTH
        val maximumRemaining = PasswordVaultLimits.NONCE_LENGTH +
            PasswordVaultLimits.CIPHERTEXT_MAX_LENGTH +
            PasswordVaultLimits.TAG_LENGTH
        if (remaining < minimumRemaining || remaining > maximumRemaining) {
            throw VaultFormatException("Invalid record payload length: $remaining")
        }
        val ciphertextLength = remaining -
            PasswordVaultLimits.NONCE_LENGTH -
            PasswordVaultLimits.TAG_LENGTH
        if (ciphertextLength !in PasswordVaultLimits.CIPHERTEXT_MIN_LENGTH..
            PasswordVaultLimits.CIPHERTEXT_MAX_LENGTH
        ) {
            throw VaultFormatException("Invalid record ciphertext length: $ciphertextLength")
        }
        val nonceStart = headerLength
        val ciphertextStart = nonceStart + PasswordVaultLimits.NONCE_LENGTH
        val tagStart = ciphertextStart + ciphertextLength
        val end = tagStart + PasswordVaultLimits.TAG_LENGTH
        if (end != bytes.size) {
            throw VaultFormatException("Record length mismatch")
        }
        return VaultRecord(
            id = id,
            name = String(nameChars),
            nonce = bytes.copyOfRange(nonceStart, ciphertextStart),
            ciphertext = bytes.copyOfRange(ciphertextStart, tagStart),
            tag = bytes.copyOfRange(tagStart, end),
            rawRecord = bytes.copyOf()
        )
    }
}
