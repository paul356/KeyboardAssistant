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
    id: Int = 1,
    name: String = "Wifi",
    nonce: ByteArray = ByteArray(12) { (it + 0x11).toByte() },
    ciphertext: ByteArray = ByteArray(8) { (it + 0x22).toByte() },
    tag: ByteArray = ByteArray(16) { (it + 0x33).toByte() },
    magic: String = "PR",
    version: Int = 2
): ByteArray {
    val nameBytes = name.toByteArray(Charsets.US_ASCII)
    val out = ByteArray(5 + nameBytes.size + nonce.size + ciphertext.size + tag.size)
    out[0] = magic[0].code.toByte()
    out[1] = magic[1].code.toByte()
    out[2] = version.toByte()
    out[3] = id.toByte()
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

internal fun buildIndexBytes(vararg ids: Int): ByteArray {
    val out = ByteArray(PasswordVaultLimits.INDEX_LENGTH)
    for (id in ids) {
        require(id in PasswordVaultLimits.ID_MIN..PasswordVaultLimits.ID_MAX)
        val bitIndex = id - 1
        val byteIndex = bitIndex / 8
        val bit = bitIndex % 8
        out[byteIndex] = (out[byteIndex].toInt() or (1 shl bit)).toByte()
    }
    return out
}

internal fun buildValidMeta(): VaultMeta = VaultMetaParser.parse(buildMetaBytes())

internal fun buildValidRecord(
    id: Int = 1,
    name: String = "Wifi",
    ciphertextLength: Int = 8
): VaultRecord = VaultRecordParser.parse(
    buildRecordBytes(
        id = id,
        name = name,
        ciphertext = ByteArray(ciphertextLength) { (it + 0x22).toByte() }
    ),
    id
)
