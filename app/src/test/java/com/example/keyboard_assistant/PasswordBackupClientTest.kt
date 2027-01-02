// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private data class SelectCall(val kind: Int, val offset: Int, val name: String?)

private class FakePasswordBackupTransport(
    private val metaBlob: ByteArray = ByteArray(0),
    private val nameList: ByteArray = ByteArray(0),
    private val records: Map<String, ByteArray> = emptyMap(),
    private val revisionBlob: ByteArray? = null,
    private val chunkSize: Int = 16,
    private val missing: Boolean = false,
    val selectFailures: ArrayDeque<PasswordBackupException> = ArrayDeque(),
    val readDataFailures: ArrayDeque<PasswordBackupException> = ArrayDeque(),
    val readFailuresAtCall: MutableMap<Int, PasswordBackupException> = mutableMapOf()
) : PasswordBackupTransport {
    var writeSelectCalls = 0
    var readDataCalls = 0
    val selectHistory = mutableListOf<SelectCall>()
    val selectPayloadHistory = mutableListOf<ByteArray>()
    private var currentBlob: ByteArray = ByteArray(0)
    private var currentOffset = 0

    override suspend fun writeSelect(kind: Int, offset: Int, name: String?) {
        if (missing) throw PasswordBackupException.Unsupported()
        writeSelectCalls++
        selectFailures.removeFirstOrNull()?.let { throw it }
        selectHistory.add(SelectCall(kind, offset, name))
        selectPayloadHistory.add(PasswordBackupSelectCodec.encode(kind, offset, name))
        currentBlob = when (kind) {
            PasswordBackupSelectCodec.KIND_META -> metaBlob
            PasswordBackupSelectCodec.KIND_NAME_LIST -> nameList
            PasswordBackupSelectCodec.KIND_RECORD -> records[name ?: ""] ?: ByteArray(0)
            PasswordBackupSelectCodec.KIND_REVISION -> revisionBlob ?: ByteArray(0)
            else -> ByteArray(0)
        }
        currentOffset = offset
    }

    override suspend fun readData(): ByteArray {
        if (missing) throw PasswordBackupException.Unsupported()
        readDataCalls++
        readFailuresAtCall.remove(readDataCalls)?.let { throw it }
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
    fun emptyNameListAndEmptyMetaIsUninitialized() = runBlocking {
        val transport = FakePasswordBackupTransport(chunkSize = 16)
        val result = PasswordBackupClient(transport, maxRetries = 1).readVault()
        assertEquals(VaultReadResult.Uninitialized, result)
        assertEquals(
            listOf(
                SelectCall(PasswordBackupSelectCodec.KIND_NAME_LIST, 0, null),
                SelectCall(PasswordBackupSelectCodec.KIND_META, 0, null)
            ),
            transport.selectHistory
        )
        assertEquals(2, transport.readDataCalls)
    }

    @Test
    fun metaReassemblesAcrossChunkSizesAndVerifiesOffsetsAndPayloads() = runBlocking {
        val metaBytes = buildMetaBytes(iterations = 100_000L)
        for (chunkSize in listOf(1, 16, 22, 84)) {
            val transport = FakePasswordBackupTransport(
                metaBlob = metaBytes,
                nameList = ByteArray(0),
                chunkSize = chunkSize
            )
            val result = PasswordBackupClient(transport, maxRetries = 1).readVault()
            assertTrue("chunkSize=$chunkSize result=$result", result is VaultReadResult.Empty)
            val meta = (result as VaultReadResult.Empty).meta
            assertEquals(100_000L, meta.iterations)
            assertArrayEquals(metaBytes, meta.raw)

            val expected = listOf(
                SelectCall(PasswordBackupSelectCodec.KIND_NAME_LIST, 0, null)
            ) + expectedOffsets(metaBytes.size, chunkSize).map {
                SelectCall(PasswordBackupSelectCodec.KIND_META, it, null)
            }
            assertEquals(expected, transport.selectHistory)
            transport.selectPayloadHistory.forEachIndexed { index, payload ->
                val call = expected[index]
                assertArrayEquals(
                    PasswordBackupSelectCodec.encode(call.kind, call.offset, call.name),
                    payload
                )
                assertTrue(payload.size <= PasswordBackupSelectCodec.MAX_FRAME_LENGTH)
            }
        }
    }

    @Test
    fun emptyNameListWithValidMetaIsEmptyVault() = runBlocking {
        val metaBytes = buildMetaBytes()
        val transport = FakePasswordBackupTransport(
            metaBlob = metaBytes,
            nameList = ByteArray(0),
            chunkSize = 16
        )
        val result = PasswordBackupClient(transport, maxRetries = 1).readVault()
        assertTrue(result is VaultReadResult.Empty)
        assertArrayEquals(metaBytes, (result as VaultReadResult.Empty).meta.raw)
        assertEquals(
            setOf(PasswordBackupSelectCodec.KIND_NAME_LIST, PasswordBackupSelectCodec.KIND_META),
            transport.selectHistory.map { it.kind }.toSet()
        )
        assertFalse(transport.selectHistory.any { it.kind == PasswordBackupSelectCodec.KIND_RECORD })
    }

    @Test
    fun recordsReassembleForMinAndMaxBlobsWithChunkSizes() = runBlocking {
        val metaBytes = buildMetaBytes()
        val names = listOf("a", "N".repeat(15))
        val minRecordBytes = buildRecordBytes(
            name = "a",
            ciphertext = ByteArray(8) { 1 }
        )
        val maxRecordBytes = buildRecordBytes(
            name = "N".repeat(15),
            ciphertext = ByteArray(64) { 2 }
        )
        assertEquals(41, minRecordBytes.size)
        assertEquals(111, maxRecordBytes.size)
        val nameListBytes = buildNameListBytes(names)
        val records = mapOf(
            "a" to minRecordBytes,
            "N".repeat(15) to maxRecordBytes,
            "Unused" to buildRecordBytes(name = "Unused") // never listed, must not be selected
        )

        for (chunkSize in listOf(1, 16, 22, 111)) {
            val transport = FakePasswordBackupTransport(
                metaBlob = metaBytes,
                nameList = nameListBytes,
                records = records,
                chunkSize = chunkSize
            )
            val result = PasswordBackupClient(transport, maxRetries = 1).readVault()
            assertTrue("chunkSize=$chunkSize result=$result", result is VaultReadResult.Records)
            val parsed = result as VaultReadResult.Records
            assertEquals(emptyList<String>(), parsed.corruptNames)
            assertEquals(names, parsed.records.map { it.name })
            assertArrayEquals(minRecordBytes, parsed.records[0].rawRecord)
            assertArrayEquals(maxRecordBytes, parsed.records[1].rawRecord)

            val expected = expectedOffsets(nameListBytes.size, chunkSize).map {
                SelectCall(PasswordBackupSelectCodec.KIND_NAME_LIST, it, null)
            } + expectedOffsets(metaBytes.size, chunkSize).map {
                SelectCall(PasswordBackupSelectCodec.KIND_META, it, null)
            } + names.flatMap { name ->
                val blob = records.getValue(name)
                expectedOffsets(blob.size, chunkSize).map {
                    SelectCall(PasswordBackupSelectCodec.KIND_RECORD, it, name)
                }
            }
            assertEquals(expected, transport.selectHistory)
            transport.selectPayloadHistory.forEachIndexed { index, payload ->
                val call = expected[index]
                assertArrayEquals(
                    PasswordBackupSelectCodec.encode(call.kind, call.offset, call.name),
                    payload
                )
                assertTrue(payload.size <= PasswordBackupSelectCodec.MAX_FRAME_LENGTH)
            }
            assertEquals(
                setOf(
                    PasswordBackupSelectCodec.KIND_META,
                    PasswordBackupSelectCodec.KIND_NAME_LIST,
                    PasswordBackupSelectCodec.KIND_RECORD
                ),
                transport.selectHistory.map { it.kind }.toSet()
            )
            assertFalse(transport.selectHistory.any { it.name == "Unused" })
        }
    }

    @Test
    fun moreThanNinetyNineNamesParseAndRead() = runBlocking {
        val names = (0 until 120).map { "key" + it.toString().padStart(3, '0') }
        val nameListBytes = buildNameListBytes(names)
        val records = names.associateWith { buildRecordBytes(name = it) }
        val transport = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = nameListBytes,
            records = records,
            chunkSize = 128
        )
        val result = PasswordBackupClient(transport, maxRetries = 0).readVault()
        assertTrue(result is VaultReadResult.Records)
        val parsed = result as VaultReadResult.Records
        assertEquals(120, parsed.records.size)
        assertEquals(names, parsed.records.map { it.name })
        assertEquals(emptyList<String>(), parsed.corruptNames)
        val recordSelectNames = transport.selectHistory
            .filter { it.kind == PasswordBackupSelectCodec.KIND_RECORD }
            .map { it.name }
            .toSet()
        assertEquals(names.toSet(), recordSelectNames)
        assertTrue(transport.selectHistory.count { it.kind == PasswordBackupSelectCodec.KIND_RECORD } >= 240)
    }

    @Test
    fun corruptMetaIsErrorAndNeverGuessesInitialized() = runBlocking {
        // Empty name list + corrupt metadata bytes.
        val corruptMeta = buildMetaBytes(magic = "PX")
        val corruptTransport = FakePasswordBackupTransport(
            metaBlob = corruptMeta,
            nameList = ByteArray(0)
        )
        assertTrue(PasswordBackupClient(corruptTransport).readVault() is VaultReadResult.Error)

        // Non-empty name list + missing metadata must not be treated as initialized/empty.
        val names = listOf("Alice")
        val missingMetaTransport = FakePasswordBackupTransport(
            metaBlob = ByteArray(0),
            nameList = buildNameListBytes(names),
            records = mapOf("Alice" to buildRecordBytes(name = "Alice"))
        )
        val missingMetaResult = PasswordBackupClient(missingMetaTransport).readVault()
        assertTrue(missingMetaResult is VaultReadResult.Error)
        assertFalse(
            missingMetaTransport.selectHistory.any {
                it.kind == PasswordBackupSelectCodec.KIND_RECORD
            }
        )

        // Non-empty name list + malformed metadata bytes.
        val badMetaTransport = FakePasswordBackupTransport(
            metaBlob = ByteArray(83),
            nameList = buildNameListBytes(names),
            records = mapOf("Alice" to buildRecordBytes(name = "Alice"))
        )
        assertTrue(PasswordBackupClient(badMetaTransport).readVault() is VaultReadResult.Error)
        assertFalse(
            badMetaTransport.selectHistory.any {
                it.kind == PasswordBackupSelectCodec.KIND_RECORD
            }
        )
    }

    @Test
    fun malformedNameListIsErrorWithoutFurtherOperations() = runBlocking {
        val malformed = listOf(
            byteArrayOf(0),
            byteArrayOf(5, 'a'.code.toByte()),
            byteArrayOf(16) + ByteArray(16) { 'a'.code.toByte() },
            byteArrayOf(1, 0x80.toByte())
        )
        for (nameList in malformed) {
            val transport = FakePasswordBackupTransport(
                metaBlob = buildMetaBytes(),
                nameList = nameList
            )
            val result = PasswordBackupClient(transport).readVault()
            assertTrue("nameList=${nameList.size}", result is VaultReadResult.Error)
            assertTrue(transport.selectHistory.isNotEmpty())
            assertTrue(
                transport.selectHistory.all {
                    it.kind == PasswordBackupSelectCodec.KIND_NAME_LIST
                }
            )
            assertEquals(transport.selectHistory.size, transport.writeSelectCalls)
            assertEquals(transport.selectHistory.size, transport.readDataCalls)
        }
    }

    @Test
    fun legacyNameListPayloadsMapToUnsupportedWithoutOtherReads() = runBlocking {
        val legacyPayloads = listOf(
            buildLegacyV2Blob(name = "Wifi"),
            buildMetaBytes()
        )
        for (nameList in legacyPayloads) {
            val transport = FakePasswordBackupTransport(
                metaBlob = buildMetaBytes(),
                nameList = nameList,
                chunkSize = 84
            )
            val result = PasswordBackupClient(transport).readVault()
            assertTrue("payload=${nameList.size}", result is VaultReadResult.Unsupported)
            assertTrue(transport.selectHistory.isNotEmpty())
            assertTrue(
                transport.selectHistory.all {
                    it.kind == PasswordBackupSelectCodec.KIND_NAME_LIST
                }
            )
            assertFalse(
                transport.selectHistory.any {
                    it.kind == PasswordBackupSelectCodec.KIND_META ||
                        it.kind == PasswordBackupSelectCodec.KIND_RECORD
                }
            )
        }
    }

    @Test
    fun oversizedMetaIsRejectedAndStopsBounded() = runBlocking {
        val oversized = buildMetaBytes() + byteArrayOf(1)
        assertEquals(85, oversized.size)
        val transport = FakePasswordBackupTransport(
            metaBlob = oversized,
            nameList = ByteArray(0),
            chunkSize = 16
        )
        val result = PasswordBackupClient(transport).readVault()
        assertTrue(result is VaultReadResult.Error)
        // Name-list EOF plus meta chunks at offsets 0,16,32,48,64,80.
        assertEquals(
            6,
            transport.selectHistory.count { it.kind == PasswordBackupSelectCodec.KIND_META }
        )

        val singleChunkTransport = FakePasswordBackupTransport(
            metaBlob = oversized,
            nameList = ByteArray(0),
            chunkSize = 100
        )
        assertTrue(PasswordBackupClient(singleChunkTransport).readVault() is VaultReadResult.Error)
        assertEquals(
            1,
            singleChunkTransport.selectHistory.count {
                it.kind == PasswordBackupSelectCodec.KIND_META
            }
        )
    }

    @Test
    fun oversizedNameListIsRejectedWithoutTruncation() = runBlocking {
        val oversized = ByteArray(PasswordVaultLimits.NAME_LIST_MAX_LENGTH + 1)
        val transport = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = oversized,
            chunkSize = 4096
        )
        val result = PasswordBackupClient(transport).readVault()
        assertTrue(result is VaultReadResult.Error)
        val message = (result as VaultReadResult.Error).message
        assertTrue(message, message.contains("name list"))
        assertTrue(message, message.contains("oversize"))
        assertTrue(
            transport.selectHistory.all {
                it.kind == PasswordBackupSelectCodec.KIND_NAME_LIST
            }
        )
    }

    @Test
    fun corruptRecordsAreSkippedAndListedByNameInOrder() = runBlocking {
        val metaBytes = buildMetaBytes()
        val names = listOf(
            "BadMagic",
            "Good",
            "Mismatch",
            "Missing",
            "OversizedBlob15",
            "V2"
        )
        val validRecord = buildRecordBytes(name = "Good")
        val badMagic = buildRecordBytes(name = "BadMagic", magic = "PX")
        val wrongName = buildRecordBytes(name = "Wrong")
        val oversized = buildRecordBytes(
            name = "OversizedBlob15",
            ciphertext = ByteArray(64) { 2 }
        ) + byteArrayOf(1)
        assertEquals(112, oversized.size)
        val legacyV2 = buildLegacyV2Blob(name = "V2")

        val transport = FakePasswordBackupTransport(
            metaBlob = metaBytes,
            nameList = buildNameListBytes(names),
            records = mapOf(
                "BadMagic" to badMagic,
                "Good" to validRecord,
                "Mismatch" to wrongName,
                "Missing" to ByteArray(0),
                "OversizedBlob15" to oversized,
                "V2" to legacyV2,
                "Unused" to buildRecordBytes(name = "Unused")
            ),
            chunkSize = 16
        )
        val result = PasswordBackupClient(transport).readVault()
        assertTrue(result is VaultReadResult.Records)
        val parsed = result as VaultReadResult.Records
        assertEquals(listOf("Good"), parsed.records.map { it.name })
        assertArrayEquals(validRecord, parsed.records[0].rawRecord)
        assertEquals(
            listOf("BadMagic", "Mismatch", "Missing", "OversizedBlob15", "V2"),
            parsed.corruptNames
        )
        assertEquals(
            names.toSet(),
            transport.selectHistory
                .filter { it.kind == PasswordBackupSelectCodec.KIND_RECORD }
                .map { it.name }
                .toSet()
        )
        assertFalse(transport.selectHistory.any { it.name == "Unused" })
    }

    @Test
    fun missingCharacteristicsReportUnsupported() = runBlocking {
        val missingTransport = FakePasswordBackupTransport(missing = true)
        assertTrue(PasswordBackupClient(missingTransport).readVault() is VaultReadResult.Unsupported)
        assertEquals(0, missingTransport.writeSelectCalls)
        assertEquals(0, missingTransport.readDataCalls)

        val selectUnsupported = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = ByteArray(0)
        )
        selectUnsupported.selectFailures.addLast(PasswordBackupException.Unsupported())
        assertTrue(PasswordBackupClient(selectUnsupported).readVault() is VaultReadResult.Unsupported)
        assertEquals(1, selectUnsupported.writeSelectCalls)
        assertEquals(0, selectUnsupported.readDataCalls)

        val dataUnsupported = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = ByteArray(0)
        )
        dataUnsupported.readDataFailures.addLast(PasswordBackupException.Unsupported())
        assertTrue(PasswordBackupClient(dataUnsupported).readVault() is VaultReadResult.Unsupported)
        assertEquals(1, dataUnsupported.writeSelectCalls)
        assertEquals(1, dataUnsupported.readDataCalls)

        val disconnected = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = ByteArray(0)
        )
        disconnected.readDataFailures.addLast(PasswordBackupException.Disconnected())
        assertEquals(
            VaultReadResult.Error("Keyboard is not connected"),
            PasswordBackupClient(disconnected).readVault()
        )
    }

    @Test
    fun transientFailuresAreRetriedBounded() = runBlocking {
        // Recover from one read failure by redoing select+read.
        val recoverTransport = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = ByteArray(0),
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
        assertTrue(retries[0].first.contains("kind=1 offset=0"))
        assertEquals(1, retries[0].second)
        assertEquals(
            listOf(
                SelectCall(PasswordBackupSelectCodec.KIND_NAME_LIST, 0, null),
                SelectCall(PasswordBackupSelectCodec.KIND_NAME_LIST, 0, null),
                SelectCall(PasswordBackupSelectCodec.KIND_META, 0, null),
                SelectCall(PasswordBackupSelectCodec.KIND_META, 84, null)
            ),
            recoverTransport.selectHistory
        )
        assertEquals(4, recoverTransport.readDataCalls)

        // Recover from one select failure by redoing select+read.
        val selectRecover = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = ByteArray(0),
            chunkSize = 84
        )
        selectRecover.selectFailures.addLast(PasswordBackupException.Timeout())
        val selectRetries = mutableListOf<Pair<String, Int>>()
        val selectRecovered = PasswordBackupClient(
            transport = selectRecover,
            maxRetries = 1,
            onRetry = { description, attempt -> selectRetries.add(description to attempt) }
        ).readVault()
        assertTrue(selectRecovered is VaultReadResult.Empty)
        assertEquals(1, selectRetries.size)
        assertEquals(4, selectRecover.writeSelectCalls)
        assertEquals(3, selectRecover.readDataCalls)

        // Persistent transient failure stops after maxRetries + 1 attempts.
        val failingTransport = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = ByteArray(0)
        )
        repeat(5) { failingTransport.readDataFailures.addLast(PasswordBackupException.Timeout()) }
        val failed = PasswordBackupClient(failingTransport, maxRetries = 1).readVault()
        assertTrue(failed is VaultReadResult.Error)
        assertEquals(2, failingTransport.writeSelectCalls)
        assertEquals(2, failingTransport.readDataCalls)
    }

    @Test
    fun nonTransientFailuresAreNotRetried() = runBlocking {
        val transport = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = ByteArray(0)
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
        val firstReadCancelled = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = buildNameListBytes(listOf("Alice")),
            records = mapOf("Alice" to buildRecordBytes(name = "Alice")),
            chunkSize = 84
        )
        firstReadCancelled.readDataFailures.addLast(PasswordBackupException.Cancelled())
        val firstResult = PasswordBackupClient(firstReadCancelled, maxRetries = 3).readVault()
        assertTrue(firstResult is VaultReadResult.Cancelled)
        assertEquals(1, firstReadCancelled.writeSelectCalls)
        assertEquals(1, firstReadCancelled.readDataCalls)
        assertEquals(
            listOf(SelectCall(PasswordBackupSelectCodec.KIND_NAME_LIST, 0, null)),
            firstReadCancelled.selectHistory
        )

        val selectCancelled = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = ByteArray(0)
        )
        selectCancelled.selectFailures.addLast(PasswordBackupException.Cancelled())
        assertTrue(PasswordBackupClient(selectCancelled).readVault() is VaultReadResult.Cancelled)
        assertEquals(0, selectCancelled.readDataCalls)

        // Cancel during the record read (after name-list EOF, meta chunks).
        val recordCancelled = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(),
            nameList = buildNameListBytes(listOf("Alice")),
            records = mapOf("Alice" to buildRecordBytes(name = "Alice")),
            chunkSize = 84
        )
        recordCancelled.readFailuresAtCall[5] = PasswordBackupException.Cancelled()
        val recordResult = PasswordBackupClient(recordCancelled, maxRetries = 3).readVault()
        assertTrue(recordResult is VaultReadResult.Cancelled)
        assertEquals(5, recordCancelled.writeSelectCalls)
        assertEquals(5, recordCancelled.readDataCalls)
        assertEquals(
            SelectCall(PasswordBackupSelectCodec.KIND_RECORD, 0, "Alice"),
            recordCancelled.selectHistory.last()
        )
        assertEquals(1, recordCancelled.selectHistory.count {
            it.kind == PasswordBackupSelectCodec.KIND_RECORD
        })
    }

    @Test
    fun revisionReadsKind3EightByteLittleEndianViaBoundedSelectRead() = runBlocking {
        val values = listOf(
            0UL to ByteArray(8),
            1UL to byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0),
            0x0102030405060708UL to byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1),
            ULong.MAX_VALUE to ByteArray(8) { 0xFF.toByte() }
        )
        for ((value, expectedBytes) in values) {
            assertArrayEquals(expectedBytes, VaultRevisionCodec.encodeUInt64LE(value))
            assertEquals(value, VaultRevisionCodec.decodeUInt64LE(expectedBytes))
            for (chunkSize in listOf(1, 8, 16)) {
                val transport = FakePasswordBackupTransport(
                    revisionBlob = expectedBytes,
                    chunkSize = chunkSize
                )
                val result = PasswordBackupClient(transport, maxRetries = 1).readVaultRevision()
                assertEquals("chunk=$chunkSize value=$value", VaultRevisionResult.Supported(value), result)
                assertTrue(
                    "Only kind 3 may be read",
                    transport.selectHistory.all { it.kind == PasswordBackupSelectCodec.KIND_REVISION }
                )
                assertEquals(PasswordBackupSelectCodec.KIND_REVISION, transport.selectPayloadHistory[0][0].toInt())
                assertArrayEquals(byteArrayOf(3, 0, 0, 0), transport.selectPayloadHistory[0])
                assertTrue(transport.readDataCalls >= 1)
            }
        }
    }

    @Test
    fun revisionProtocolUnsupportedCasesMapToUnsupported() = runBlocking {
        // Missing kind 3 (firmware returns an empty read) must not fall back to
        // timestamps, metadata, record data or any cached guess.
        val missingTransport = FakePasswordBackupTransport(
            metaBlob = buildMetaBytes(iterations = 424242L),
            nameList = buildNameListBytes(listOf("Alice")),
            records = mapOf("Alice" to buildRecordBytes(name = "Alice"))
        )
        val missing = PasswordBackupClient(missingTransport, maxRetries = 0).readVaultRevision()
        assertEquals(VaultRevisionResult.Unsupported, missing)
        assertTrue(
            missingTransport.selectHistory.all { it.kind == PasswordBackupSelectCodec.KIND_REVISION }
        )

        for (badBlob in listOf(
            ByteArray(0),
            ByteArray(1),
            ByteArray(7),
            ByteArray(9),
            ByteArray(16)
        )) {
            val transport = FakePasswordBackupTransport(revisionBlob = badBlob)
            assertEquals(
                "len=${badBlob.size}",
                VaultRevisionResult.Unsupported,
                PasswordBackupClient(transport, maxRetries = 0).readVaultRevision()
            )
        }

        // App-level Unsupported on select is genuine protocol unsupported.
        val appUnsupported = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
        appUnsupported.selectFailures.addLast(PasswordBackupException.Unsupported())
        assertEquals(
            VaultRevisionResult.Unsupported,
            PasswordBackupClient(appUnsupported, maxRetries = 0).readVaultRevision()
        )

        // Explicitly rejected kind-3 select with GATT 0x06 REQUEST_NOT_SUPPORTED.
        val selectNotSupported = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
        selectNotSupported.selectFailures.addLast(
            PasswordBackupException.TransportFailure(
                message = "GATT write failed (status=6)",
                status = 0x06,
                transient = false
            )
        )
        assertEquals(
            VaultRevisionResult.Unsupported,
            PasswordBackupClient(selectNotSupported, maxRetries = 0).readVaultRevision()
        )

        // Malformed/oversized bounded reads are protocol/format unsupported.
        val malformedRead = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
        malformedRead.readFailuresAtCall[1] = PasswordBackupException.MalformedData("bad")
        assertEquals(
            VaultRevisionResult.Unsupported,
            PasswordBackupClient(malformedRead, maxRetries = 0).readVaultRevision()
        )
        val oversizedRead = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
        oversizedRead.readFailuresAtCall[1] = PasswordBackupException.OversizedBlob("bad")
        assertEquals(
            VaultRevisionResult.Unsupported,
            PasswordBackupClient(oversizedRead, maxRetries = 0).readVaultRevision()
        )
    }

    @Test
    fun revisionTransientTransportErrorsMapToRetryableErrorNotUnsupported() = runBlocking {
        // Every non-protocol transport status (including 0x06 on a data read)
        // must remain retryable error, never firmware-unsupported.
        for (status in listOf(0x03, 0x05, 0x85, 0x86)) {
            val selectFailure = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
            selectFailure.selectFailures.addLast(
                PasswordBackupException.TransportFailure(
                    message = "GATT write failed (status=$status)",
                    status = status,
                    transient = false
                )
            )
            val result = PasswordBackupClient(selectFailure, maxRetries = 0).readVaultRevision()
            assertTrue(
                "select status=$status must be Error, got $result",
                result is VaultRevisionResult.Error
            )
        }
        // 0x06 is unsupported only on the kind-3 select write, not on readData.
        for (status in listOf(0x03, 0x05, 0x06, 0x85, 0x86)) {
            val readFailure = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
            readFailure.readFailuresAtCall[1] = PasswordBackupException.TransportFailure(
                message = "GATT read failed (status=$status)",
                status = status,
                transient = false
            )
            val readResult = PasswordBackupClient(readFailure, maxRetries = 0).readVaultRevision()
            assertTrue(
                "read status=$status must be Error, got $readResult",
                readResult is VaultRevisionResult.Error
            )
        }

        val timeout = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
        timeout.readFailuresAtCall[1] = PasswordBackupException.Timeout()
        timeout.readFailuresAtCall[2] = PasswordBackupException.Timeout()
        val timeoutResult = PasswordBackupClient(timeout, maxRetries = 1).readVaultRevision()
        assertTrue("timeout must be Error, got $timeoutResult", timeoutResult is VaultRevisionResult.Error)
        // Transient failure was retried once (one extra select+read pair).
        assertEquals(2, timeout.selectHistory.size)

        val inFlight = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
        inFlight.selectFailures.addLast(
            PasswordBackupException.TransportFailure(
                message = "Another Bluetooth operation is in progress",
                transient = false
            )
        )
        assertTrue(
            PasswordBackupClient(inFlight, maxRetries = 0).readVaultRevision()
                is VaultRevisionResult.Error
        )

        val disconnected = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
        disconnected.readFailuresAtCall[1] = PasswordBackupException.Disconnected()
        assertTrue(
            PasswordBackupClient(disconnected, maxRetries = 0).readVaultRevision()
                is VaultRevisionResult.Error
        )

        val cancelled = FakePasswordBackupTransport(revisionBlob = ByteArray(8))
        cancelled.selectFailures.addLast(PasswordBackupException.Cancelled("cancelled"))
        assertTrue(
            PasswordBackupClient(cancelled, maxRetries = 0).readVaultRevision()
                is VaultRevisionResult.Cancelled
        )
    }

    @Test
    fun revisionReaderInterfaceIsInjectableForPureTests() = runBlocking {
        val reader = object : VaultRevisionReader {
            override suspend fun readRevision(): VaultRevisionResult =
                VaultRevisionResult.Supported(41UL)
        }
        assertEquals(VaultRevisionResult.Supported(41UL), reader.readRevision())

        val fake = FakePasswordBackupTransport(
            revisionBlob = VaultRevisionCodec.encodeUInt64LE(99UL)
        )
        val clientReader = object : VaultRevisionReader {
            override suspend fun readRevision(): VaultRevisionResult =
                PasswordBackupClient(fake, maxRetries = 0).readVaultRevision()
        }
        assertEquals(VaultRevisionResult.Supported(99UL), clientReader.readRevision())
    }
}
