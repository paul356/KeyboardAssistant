// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

internal fun buildMetaBytes(
    iterations: Long = 1000L,
    magic: String = "PM",
    version: Int = 1,
    reserved: Int = 0,
    salt: ByteArray = ByteArray(16) { (it + 1).toByte() },
    wrappedKeyNonce: ByteArray = ByteArray(12) { (it + 0x20).toByte() },
    wrappedKey: ByteArray = ByteArray(32) { (it + 0x40).toByte() },
    tag: ByteArray = ByteArray(16) { (it + 0x60).toByte() }
): ByteArray {
    require(salt.size == 16)
    require(wrappedKeyNonce.size == 12)
    require(wrappedKey.size == 32)
    require(tag.size == 16)
    val out = ByteArray(PasswordVaultLimits.META_LENGTH)
    out[0] = magic[0].code.toByte()
    out[1] = magic[1].code.toByte()
    out[2] = version.toByte()
    out[3] = reserved.toByte()
    out[4] = (iterations and 0xFF).toByte()
    out[5] = ((iterations shr 8) and 0xFF).toByte()
    out[6] = ((iterations shr 16) and 0xFF).toByte()
    out[7] = ((iterations shr 24) and 0xFF).toByte()
    System.arraycopy(salt, 0, out, 8, 16)
    System.arraycopy(wrappedKeyNonce, 0, out, 24, 12)
    System.arraycopy(wrappedKey, 0, out, 36, 32)
    System.arraycopy(tag, 0, out, 68, 16)
    return out
}

internal fun buildRecordBytes(
    name: String = "Wifi",
    nonce: ByteArray = ByteArray(12) { (it + 0x11).toByte() },
    ciphertext: ByteArray = ByteArray(8) { (it + 0x22).toByte() },
    tag: ByteArray = ByteArray(16) { (it + 0x33).toByte() },
    magic: String = "PR",
    version: Int = 3
): ByteArray {
    val nameBytes = name.toByteArray(Charsets.UTF_8)
    val out = ByteArray(4 + nameBytes.size + nonce.size + ciphertext.size + tag.size)
    out[0] = magic[0].code.toByte()
    out[1] = magic[1].code.toByte()
    out[2] = version.toByte()
    out[3] = nameBytes.size.toByte()
    System.arraycopy(nameBytes, 0, out, 4, nameBytes.size)
    var pos = 4 + nameBytes.size
    System.arraycopy(nonce, 0, out, pos, nonce.size)
    pos += nonce.size
    System.arraycopy(ciphertext, 0, out, pos, ciphertext.size)
    pos += ciphertext.size
    System.arraycopy(tag, 0, out, pos, tag.size)
    return out
}

/**
 * Builds a legacy v2-format blob for rejection tests. This is intentionally not
 * a supported record: v2 had a slot byte after the version and is never parsed.
 */
internal fun buildLegacyV2Blob(
    name: String = "Wifi",
    nonce: ByteArray = ByteArray(12) { (it + 0x11).toByte() },
    ciphertext: ByteArray = ByteArray(8) { (it + 0x22).toByte() },
    tag: ByteArray = ByteArray(16) { (it + 0x33).toByte() }
): ByteArray {
    val nameBytes = name.toByteArray(Charsets.UTF_8)
    val out = ByteArray(5 + nameBytes.size + nonce.size + ciphertext.size + tag.size)
    out[0] = 'P'.code.toByte()
    out[1] = 'R'.code.toByte()
    out[2] = 2
    out[3] = 0x01
    out[4] = nameBytes.size.toByte()
    System.arraycopy(nameBytes, 0, out, 5, nameBytes.size)
    var pos = 5 + nameBytes.size
    System.arraycopy(nonce, 0, out, pos, nonce.size)
    pos += nonce.size
    System.arraycopy(ciphertext, 0, out, pos, ciphertext.size)
    pos += ciphertext.size
    System.arraycopy(tag, 0, out, pos, tag.size)
    return out
}

internal fun buildValidMeta(): VaultMeta = VaultMetaParser.parse(buildMetaBytes())

internal fun buildValidRecord(
    name: String = "Wifi",
    ciphertextLength: Int = 8
): VaultRecord = VaultRecordParser.parse(
    buildRecordBytes(
        name = name,
        ciphertext = ByteArray(ciphertextLength) { (it + 0x22).toByte() }
    )
)

/** Builds a record instance directly for UI-analysis tests with invalid legacy names. */
internal fun buildRawVaultRecord(name: String): VaultRecord = VaultRecord(
    name = name,
    nonce = ByteArray(12),
    ciphertext = ByteArray(8),
    tag = ByteArray(16),
    rawRecord = ByteArray(0)
)

internal fun buildNameListBytes(names: List<String>): ByteArray = VaultNameListParser.encode(names)
