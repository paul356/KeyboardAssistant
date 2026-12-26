// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakePasswordBackupTransport(
    private val index: ByteArray = ByteArray(13),
    private val blobs: Map<Int, ByteArray> = emptyMap(),
    private val chunkSize: Int = 16,
    private val missing: Boolean = false,
    val indexFailures: ArrayDeque<PasswordBackupException> = ArrayDeque(),
    val writeSelectFailures: ArrayDeque<PasswordBackupException> = ArrayDeque(),
    val readDataFailures: ArrayDeque<PasswordBackupException> = ArrayDeque()
) : PasswordBackupTransport {
    var indexCalls = 0
    var writeSelectCalls = 0
    var readDataCalls = 0
    val selectHistory = mutableListOf<Pair<Int, Int>>()
    val selectPayloadHistory = mutableListOf<ByteArray>()
    private var currentBlob: ByteArray = ByteArray(0)
    private var currentOffset = 0

    override suspend fun readIndex(): ByteArray {
        if (missing) throw PasswordBackupException.Unsupported()
        indexCalls++
        indexFailures.removeFirstOrNull()?.let { throw it }
        return index.copyOf()
    }

    override suspend fun writeSelect(selector: Int, offset: Int) {
        if (missing) throw PasswordBackupException.Unsupported()
        writeSelectCalls++
        writeSelectFailures.removeFirstOrNull()?.let { throw it }
        selectHistory.add(selector to offset)
        selectPayloadHistory.add(PasswordBackupSelectCodec.encode(selector, offset))
        currentBlob = blobs[selector] ?: ByteArray(0)
        currentOffset = offset
    }

    override suspend fun readData(): ByteArray {
        if (missing) throw PasswordBackupException.Unsupported()
        readDataCalls++
        readDataFailures.removeFirstOrNull()?.let { throw it }
        if (currentOffset >= currentBlob.size) return ByteArray(0)
        val end = minOf(currentOffset + chunkSize, currentBlob.size)
        val chunk = currentBlob.copyOfRange(currentOffset, end)
        currentOffset += chunk.size
        return chunk
    }
}

class PasswordBackupClientTest {

    private fun expectedOffsets(length: Int, chunkSize: Int): List<Int> {
        val offsets = mutableListOf<Int>()
        var offset = 0
        while (offset < length) {
            offsets.add(offset)
            offset += minOf(chunkSize, length - offset)
        }
        offsets.add(length)
        return offsets
    }

    @Test
    fun selectPayloadBytesAreExactFourByteLittleEndian() {
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), PasswordBackupSelectCodec.encode(0, 0))
        assertArrayEquals(byteArrayOf(1, 2, 1, 0), PasswordBackupSelectCodec.encode(1, 0x0102))
        assertArrayEquals(byteArrayOf(99, 0xFF.toByte(), 0xFF.toByte(), 0), PasswordBackupSelectCodec.encode(99, 0xFFFF))
    }

    @Test
    fun metaReassemblesAcrossChunkSizesAndVerifiesOffsets() = runBlocking {
        val metaBytes = buildMetaBytes(iterations = 100_000L)
        for (chunkSize in listOf(1, 16, 22, 84)) {
            val transport = FakePasswordBackupTransport(
                index = ByteArray(13),
                blobs = mapOf(0 to metaBytes),
                chunkSize = chunkSize
            )
            val result = PasswordBackupClient(transport, maxRetries = 1).readVault()
            assertTrue("chunkSize=$chunkSize result=$result", result is VaultReadResult.Empty)
            val meta = (result as VaultReadResult.Empty).meta
            assertEquals(100_000L, meta.iterations)
            assertArrayEquals(metaBytes, meta.raw)

            val expected = expectedOffsets(metaBytes.size, chunkSize).map { 0 to it }
            assertEquals(expected, transport.selectHistory)
            transport.selectPayloadHistory.forEachIndexed { index, payload ->
                assertArrayEquals(
                    PasswordBackupSelectCodec.encode(0, expected[index].second),
                    payload
                )
            }
        }
    }

    @Test
    fun recordsReassembleForMinAndMaxBlobsWithChunkSizes() = runBlocking {
        val metaBytes = buildMetaBytes()
        val minRecordBytes = buildRecordBytes(id = 1, name = "a", ciphertext = ByteArray(8) { 1 })
        val maxRecordBytes = buildRecordBytes(
            id = 99,
            name = "N".repeat(24),
            ciphertext = ByteArray(64) { 2 }
        )
        assertEquals(42, minRecordBytes.size)
        assertEquals(121, maxRecordBytes.size)

        for (chunkSize in listOf(1, 16, 22, 121)) {
            val transport = FakePasswordBackupTransport(
                index = buildIndexBytes(1, 99),
                blobs = mapOf(
                    0 to metaBytes,
                    1 to minRecordBytes,
                    99 to maxRecordBytes,
                    5 to buildRecordBytes(id = 5) // not indexed, must never be selected
                ),
                chunkSize = chunkSize
            )
            val result = PasswordBackupClient(transport, maxRetries = 1).readVault()
            assertTrue("chunkSize=$chunkSize result=$result", result is VaultReadResult.Records)
            val records = (result as VaultReadResult.Records)
            assertEquals(emptyList<Int>(), records.corruptIds)
            assertEquals(listOf(1, 99), records.records.map { it.id })
            assertEquals("a", records.records[0].name)
            assertEquals("N".repeat(24), records.records[1].name)
            assertArrayEquals(minRecordBytes, records.records[0].rawRecord)
            assertArrayEquals(maxRecordBytes, records.records[1].rawRecord)
            assertEquals(setOf(0, 1, 99), transport.selectHistory.map { it.first }.toSet())

            val expected = expectedOffsets(metaBytes.size, chunkSize).map { 0 to it } +
                expectedOffsets(42, chunkSize).map { 1 to it } +
                expectedOffsets(121, chunkSize).map { 99 to it }
            assertEquals(expected, transport.selectHistory)
        }
    }

    @Test
    fun emptyFirstChunkMeansEofAndUninitializedVault() = runBlocking {
        val transport = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = emptyMap(),
            chunkSize = 16
        )
        val result = PasswordBackupClient(transport, maxRetries = 1).readVault()
        assertEquals(VaultReadResult.Uninitialized, result)
        assertEquals(listOf(0 to 0), transport.selectHistory)
        assertEquals(1, transport.readDataCalls)
    }

    @Test
    fun emptyIndexWithValidMetaIsEmptyVault() = runBlocking {
        val metaBytes = buildMetaBytes()
        val transport = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = mapOf(0 to metaBytes),
            chunkSize = 16
        )
        val result = PasswordBackupClient(transport, maxRetries = 1).readVault()
        assertTrue(result is VaultReadResult.Empty)
        assertArrayEquals(metaBytes, (result as VaultReadResult.Empty).meta.raw)
    }

    @Test
    fun corruptMetaIsErrorAndNeverGuessesInitialized() = runBlocking {
        // Empty index + corrupt metadata bytes.
        val corruptMeta = buildMetaBytes(magic = "PX")
        val emptyIndexTransport = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = mapOf(0 to corruptMeta)
        )
        assertTrue(
            PasswordBackupClient(emptyIndexTransport).readVault() is VaultReadResult.Error
        )

        // Non-empty index + missing metadata must not be treated as initialized/empty.
        val missingMetaTransport = FakePasswordBackupTransport(
            index = buildIndexBytes(1),
            blobs = mapOf(1 to buildRecordBytes(id = 1))
        )
        val missingMetaResult = PasswordBackupClient(missingMetaTransport).readVault()
        assertTrue(missingMetaResult is VaultReadResult.Error)
        assertFalse(missingMetaTransport.selectHistory.any { it.first == 1 })

        // Non-empty index + malformed metadata.
        val badMetaTransport = FakePasswordBackupTransport(
            index = buildIndexBytes(1),
            blobs = mapOf(0 to ByteArray(83), 1 to buildRecordBytes(id = 1))
        )
        assertTrue(PasswordBackupClient(badMetaTransport).readVault() is VaultReadResult.Error)
    }

    @Test
    fun malformedIndexLengthIsErrorWithoutFurtherOperations() = runBlocking {
        for (index in listOf(ByteArray(12), ByteArray(14), ByteArray(0))) {
            val transport = FakePasswordBackupTransport(index = index)
            val result = PasswordBackupClient(transport).readVault()
            assertTrue("size=${index.size}", result is VaultReadResult.Error)
            assertEquals(0, transport.writeSelectCalls)
            assertEquals(0, transport.readDataCalls)
        }
    }

    @Test
    fun oversizedMetaIsRejectedAndStopsBounded() = runBlocking {
        val oversized = buildMetaBytes() + byteArrayOf(1)
        assertEquals(85, oversized.size)
        val transport = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = mapOf(0 to oversized),
            chunkSize = 16
        )
        val result = PasswordBackupClient(transport).readVault()
        assertTrue(result is VaultReadResult.Error)
        // Chunks at offsets 0,16,32,48,64,80; the last chunk pushes past 84.
        assertEquals(6, transport.writeSelectCalls)

        val singleChunkTransport = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = mapOf(0 to oversized),
            chunkSize = 100
        )
        assertTrue(PasswordBackupClient(singleChunkTransport).readVault() is VaultReadResult.Error)
        assertEquals(1, singleChunkTransport.writeSelectCalls)
    }

    @Test
    fun corruptRecordsAreSkippedAndCountedIncludingOversize() = runBlocking {
        val metaBytes = buildMetaBytes()
        val validRecord = buildRecordBytes(id = 1, name = "Good")
        val badMagic = buildRecordBytes(id = 3, magic = "PX")
        val mismatchedId = buildRecordBytes(id = 9, name = "Wrong")
        val oversized = buildRecordBytes(
            id = 5,
            name = "N".repeat(24),
            ciphertext = ByteArray(64) { 2 }
        ) + byteArrayOf(1)
        assertEquals(122, oversized.size)

        val transport = FakePasswordBackupTransport(
            index = buildIndexBytes(1, 2, 3, 4, 5),
            blobs = mapOf(
                0 to metaBytes,
                1 to validRecord,
                // 2 missing
                3 to badMagic,
                4 to mismatchedId,
                5 to oversized
            ),
            chunkSize = 16
        )
        val result = PasswordBackupClient(transport).readVault()
        assertTrue(result is VaultReadResult.Records)
        val records = result as VaultReadResult.Records
        assertEquals(listOf(1), records.records.map { it.id })
        assertEquals("Good", records.records[0].name)
        assertEquals(listOf(2, 3, 4, 5), records.corruptIds)
        assertFalse(transport.selectHistory.any { it.first > 5 })
    }

    @Test
    fun missingCharacteristicsReportUnsupported() = runBlocking {
        val missingTransport = FakePasswordBackupTransport(missing = true)
        assertTrue(PasswordBackupClient(missingTransport).readVault() is VaultReadResult.Unsupported)
        assertEquals(0, missingTransport.indexCalls)

        val writeUnsupported = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = mapOf(0 to buildMetaBytes())
        )
        writeUnsupported.writeSelectFailures.addLast(PasswordBackupException.Unsupported())
        val result = PasswordBackupClient(writeUnsupported).readVault()
        assertTrue(result is VaultReadResult.Unsupported)
        assertEquals(1, writeUnsupported.writeSelectCalls)
        assertEquals(0, writeUnsupported.readDataCalls)
    }

    @Test
    fun transientFailuresAreRetriedBounded() = runBlocking {
        // Recover from one read failure by redoing select+read.
        val recoverTransport = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = mapOf(0 to buildMetaBytes()),
            chunkSize = 84
        )
        recoverTransport.readDataFailures.addLast(PasswordBackupException.Timeout())
        val retries = mutableListOf<Pair<String, Int>>()
        val recovered = PasswordBackupClient(
            transport = recoverTransport,
            maxRetries = 1,
            onRetry = { description, attempt -> retries.add(description to attempt) }
        ).readVault()
        assertTrue(recovered is VaultReadResult.Empty)
        assertEquals(1, retries.size)
        assertTrue(retries[0].first.contains("selector=0 offset=0"))
        assertEquals(1, retries[0].second)
        // Offset 0 attempted twice, then EOF at offset 84.
        assertEquals(
            listOf(0 to 0, 0 to 0, 0 to 84),
            recoverTransport.selectHistory
        )
        assertEquals(3, recoverTransport.readDataCalls)

        // Persistent transient failure stops after maxRetries + 1 attempts.
        val failingTransport = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = mapOf(0 to buildMetaBytes())
        )
        repeat(5) { failingTransport.readDataFailures.addLast(PasswordBackupException.Timeout()) }
        val failed = PasswordBackupClient(failingTransport, maxRetries = 1).readVault()
        assertTrue(failed is VaultReadResult.Error)
        assertEquals(2, failingTransport.writeSelectCalls)
        assertEquals(2, failingTransport.readDataCalls)

        // Index read retries are bounded too.
        val indexFailing = FakePasswordBackupTransport(index = ByteArray(13))
        repeat(5) { indexFailing.indexFailures.addLast(PasswordBackupException.Timeout()) }
        val indexResult = PasswordBackupClient(indexFailing, maxRetries = 2).readVault()
        assertTrue(indexResult is VaultReadResult.Error)
        assertEquals(3, indexFailing.indexCalls)
        assertEquals(0, indexFailing.writeSelectCalls)
    }

    @Test
    fun nonTransientFailuresAreNotRetried() = runBlocking {
        val transport = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = mapOf(0 to buildMetaBytes())
        )
        transport.readDataFailures.addLast(
            PasswordBackupException.TransportFailure(
                message = "write not permitted",
                status = 3,
                transient = false
            )
        )
        val result = PasswordBackupClient(transport, maxRetries = 3).readVault()
        assertTrue(result is VaultReadResult.Error)
        assertEquals(1, transport.writeSelectCalls)
        assertEquals(1, transport.readDataCalls)
    }

    @Test
    fun cancellationStopsWithoutFurtherOperations() = runBlocking {
        val transport = FakePasswordBackupTransport(
            index = buildIndexBytes(1),
            blobs = mapOf(
                0 to buildMetaBytes(),
                1 to buildRecordBytes(id = 1)
            )
        )
        transport.readDataFailures.addLast(PasswordBackupException.Cancelled())
        val result = PasswordBackupClient(transport, maxRetries = 3).readVault()
        assertTrue(result is VaultReadResult.Cancelled)
        assertEquals(1, transport.writeSelectCalls)
        assertEquals(1, transport.readDataCalls)
        assertEquals(listOf(0 to 0), transport.selectHistory)
        assertEquals(1, transport.indexCalls)

        val selectCancelled = FakePasswordBackupTransport(
            index = ByteArray(13),
            blobs = mapOf(0 to buildMetaBytes())
        )
        selectCancelled.writeSelectFailures.addLast(PasswordBackupException.Cancelled())
        assertTrue(PasswordBackupClient(selectCancelled).readVault() is VaultReadResult.Cancelled)
        assertEquals(0, selectCancelled.readDataCalls)
    }
}
