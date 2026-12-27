// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import java.io.ByteArrayOutputStream

/**
 * Wire-format limits for the ESP32 keyboard password backup characteristics.
 * These are pure Kotlin constants so the codecs are testable on the JVM.
 */
object PasswordVaultLimits {
    const val META_LENGTH = 84
    const val META_FORMAT_VERSION = 1
    const val RECORD_FORMAT_VERSION = 3
    const val RECORD_HEADER_LENGTH = 4
    const val MIN_ITERATIONS = 1000L
    const val MAX_ITERATIONS = 1_000_000L
    const val SALT_LENGTH = 16
    const val WRAPPED_KEY_NONCE_LENGTH = 12
    const val WRAPPED_KEY_LENGTH = 32
    const val TAG_LENGTH = 16
    const val NONCE_LENGTH = 12
    const val NAME_MIN_LENGTH = 1
    const val NAME_MAX_LENGTH = 15
    const val CIPHERTEXT_MIN_LENGTH = 8
    const val CIPHERTEXT_MAX_LENGTH = 64

    // v3 record: "PR" + version + name_len + name + nonce + ciphertext + tag.
    const val RECORD_MIN_LENGTH =
        RECORD_HEADER_LENGTH + NAME_MIN_LENGTH + NONCE_LENGTH +
            CIPHERTEXT_MIN_LENGTH + TAG_LENGTH
    const val RECORD_MAX_LENGTH =
        RECORD_HEADER_LENGTH + NAME_MAX_LENGTH + NONCE_LENGTH +
            CIPHERTEXT_MAX_LENGTH + TAG_LENGTH

    // Transport safety bounds for the streamed name-list blob, not a record count limit.
    const val NAME_LIST_MAX_LENGTH = 16 * 1024
    const val NAME_LIST_MAX_ENTRIES = 1024
}

class VaultFormatException(message: String) : Exception(message)

/**
 * Parsed vault metadata blob (kind 0).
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
 * Parsed v3 record blob, identified by its trimmed plaintext name.
 * The ciphertext is opaque AES-GCM output; this class never attempts to
 * decrypt it. The raw blob is preserved verbatim for export.
 */
data class VaultRecord(
    val name: String,
    val nonce: ByteArray,
    val ciphertext: ByteArray,
    val tag: ByteArray,
    val rawRecord: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VaultRecord) return false
        return name == other.name &&
            nonce.contentEquals(other.nonce) &&
            ciphertext.contentEquals(other.ciphertext) &&
            tag.contentEquals(other.tag) &&
            rawRecord.contentEquals(other.rawRecord)
    }

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + nonce.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        result = 31 * result + tag.contentHashCode()
        result = 31 * result + rawRecord.contentHashCode()
        return result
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
 * Parses a v3 record blob:
 * [0..1]="PR", [2]=version(3), [3]=name length (1..15),
 * [4..4+nameLen-1]=trimmed printable ASCII name (not reserved `meta`),
 * then 12-byte nonce, ciphertext (8..64), and 16-byte tag.
 * The total length must match exactly; there is no numeric record ID.
 */
object VaultRecordParser {
    fun parse(bytes: ByteArray): VaultRecord {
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
        val nameLength = bytes[3].toInt() and 0xFF
        if (nameLength !in PasswordVaultLimits.NAME_MIN_LENGTH..
            PasswordVaultLimits.NAME_MAX_LENGTH
        ) {
            throw VaultFormatException("Invalid record name length: $nameLength")
        }
        val headerLength = PasswordVaultLimits.RECORD_HEADER_LENGTH + nameLength
        val nameChars = CharArray(nameLength)
        for (i in 0 until nameLength) {
            val value = bytes[PasswordVaultLimits.RECORD_HEADER_LENGTH + i].toInt() and 0xFF
            if (value !in 0x20..0x7E) {
                throw VaultFormatException("Record name contains non-printable byte")
            }
            nameChars[i] = value.toChar()
        }
        val name = String(nameChars)
        if (PasswordNameRules.trimAsciiSpaces(name) != name) {
            throw VaultFormatException("Record name must not have leading or trailing spaces")
        }
        val validation = PasswordNameRules.validate(name)
        if (validation is PasswordNameValidation.Invalid) {
            throw VaultFormatException("Invalid record name: ${validation.error.message}")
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
            name = name,
            nonce = bytes.copyOfRange(nonceStart, ciphertextStart),
            ciphertext = bytes.copyOfRange(ciphertextStart, tagStart),
            tag = bytes.copyOfRange(tagStart, end),
            rawRecord = bytes.copyOf()
        )
    }
}

/**
 * Parses the streamed name-list blob (kind 1): concatenated
 * `[name_len (1 byte)][name bytes 1..15]` entries with no count prefix,
 * sorted strictly ascending by canonical ASCII-case-insensitive name.
 */
object VaultNameListParser {
    private fun validateStoredName(name: String) {
        if (PasswordNameRules.trimAsciiSpaces(name) != name) {
            throw VaultFormatException("Name-list entry has leading or trailing spaces")
        }
        val validation = PasswordNameRules.validate(name)
        if (validation is PasswordNameValidation.Invalid) {
            throw VaultFormatException("Invalid name-list entry: ${validation.error.message}")
        }
    }

    private fun requireSortedAfter(
        previousCanonical: String?,
        canonical: String
    ) {
        if (previousCanonical != null && canonical <= previousCanonical) {
            throw VaultFormatException("Name list is not in strictly ascending canonical order")
        }
    }

    fun parse(bytes: ByteArray): List<String> {
        if (bytes.size > PasswordVaultLimits.NAME_LIST_MAX_LENGTH) {
            throw VaultFormatException(
                "Name list exceeds ${PasswordVaultLimits.NAME_LIST_MAX_LENGTH} bytes: ${bytes.size}"
            )
        }
        val names = ArrayList<String>()
        var offset = 0
        var previousCanonical: String? = null
        while (offset < bytes.size) {
            if (names.size >= PasswordVaultLimits.NAME_LIST_MAX_ENTRIES) {
                throw VaultFormatException(
                    "Name list exceeds ${PasswordVaultLimits.NAME_LIST_MAX_ENTRIES} entries"
                )
            }
            val length = bytes[offset].toInt() and 0xFF
            offset++
            if (length !in PasswordVaultLimits.NAME_MIN_LENGTH..
                PasswordVaultLimits.NAME_MAX_LENGTH
            ) {
                throw VaultFormatException("Invalid name-list entry length: $length")
            }
            if (offset + length > bytes.size) {
                throw VaultFormatException("Truncated name-list entry")
            }
            val chars = CharArray(length)
            for (i in 0 until length) {
                val value = bytes[offset + i].toInt() and 0xFF
                if (value !in 0x20..0x7E) {
                    throw VaultFormatException("Name-list entry contains non-printable byte")
                }
                chars[i] = value.toChar()
            }
            offset += length
            val name = String(chars)
            validateStoredName(name)
            val canonical = PasswordNameRules.canonicalize(name)
            requireSortedAfter(previousCanonical, canonical)
            previousCanonical = canonical
            names.add(name)
        }
        return names
    }

    /** Encodes names in canonical order; used by tests and test fixtures. */
    fun encode(names: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        var previousCanonical: String? = null
        var entries = 0
        for (name in names) {
            if (entries >= PasswordVaultLimits.NAME_LIST_MAX_ENTRIES) {
                throw VaultFormatException(
                    "Name list exceeds ${PasswordVaultLimits.NAME_LIST_MAX_ENTRIES} entries"
                )
            }
            validateStoredName(name)
            val canonical = PasswordNameRules.canonicalize(name)
            requireSortedAfter(previousCanonical, canonical)
            previousCanonical = canonical
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            if (nameBytes.size !in PasswordVaultLimits.NAME_MIN_LENGTH..
                PasswordVaultLimits.NAME_MAX_LENGTH
            ) {
                throw VaultFormatException("Invalid name-list entry length: ${nameBytes.size}")
            }
            out.write(nameBytes.size)
            out.write(nameBytes)
            entries++
            if (out.size() > PasswordVaultLimits.NAME_LIST_MAX_LENGTH) {
                throw VaultFormatException(
                    "Name list exceeds ${PasswordVaultLimits.NAME_LIST_MAX_LENGTH} bytes"
                )
            }
        }
        return out.toByteArray()
    }
}
