// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test


class PasswordRestoreProtocolTest {

    private fun request(
        revision: ULong = 11UL,
        keyboardRevision: ULong? = 10UL,
        records: List<VaultRecord> = listOf(
            buildValidRecord("Alpha"),
            buildValidRecord("Mail")
        ),
        meta: VaultMeta = buildValidMeta()
    ): PasswordRestoreRequest = PasswordRestoreRequest(
        revision = revision,
        meta = meta,
        records = records,
        keyboardRevision = keyboardRevision
    )

    @Test
    fun encodersProduceExactFramesAndRevisionLittleEndian() {
        assertArrayEquals(
            byteArrayOf(1, 5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            PasswordRestoreEncoder.encodeBegin(0, 0UL)
        )
        assertArrayEquals(
            byteArrayOf(1, 5, 1, 0, 8, 7, 6, 5, 4, 3, 2, 1),
            PasswordRestoreEncoder.encodeBegin(1, 0x0102030405060708UL)
        )
        assertArrayEquals(
            byteArrayOf(1, 5, 0xFF.toByte(), 0, 8, 7, 6, 5, 4, 3, 2, 1),
            PasswordRestoreEncoder.encodeBegin(255, 0x0102030405060708UL)
        )
        for (badCount in listOf(-1, 256, 999)) {
            try {
                PasswordRestoreEncoder.encodeBegin(badCount, 1UL)
                throw AssertionError("expected rejection for count=$badCount")
            } catch (_: PasswordRestoreValidationException) {
            }
        }
        try {
            PasswordRestoreEncoder.encodeBegin(1, ULong.MAX_VALUE)
            throw AssertionError("expected rejection for UINT64_MAX revision")
        } catch (_: PasswordRestoreValidationException) {
        }

        val meta = buildValidMeta()
        val metaFrame = PasswordRestoreEncoder.encodeMeta(meta)
        assertEquals(86, metaFrame.size)
        assertEquals(1, metaFrame[0].toInt())
        assertEquals(6, metaFrame[1].toInt())
        assertArrayEquals(meta.raw, metaFrame.copyOfRange(2, 86))
        for (badMeta in listOf(ByteArray(83), ByteArray(85), ByteArray(0))) {
            try {
                PasswordRestoreEncoder.encodeMetaRaw(badMeta)
                throw AssertionError("expected rejection for meta size ${badMeta.size}")
            } catch (_: PasswordRestoreValidationException) {
            }
        }

        val blob41 = ByteArray(41) { (it + 1).toByte() }
        val record0 = PasswordRestoreEncoder.encodeRecord(0, blob41, count = 255)
        assertEquals(46, record0.size)
        assertArrayEquals(
            byteArrayOf(1, 7, 0, 0, 41),
            record0.copyOfRange(0, 5)
        )
        assertArrayEquals(blob41, record0.copyOfRange(5, 46))

        val blob111 = ByteArray(111) { (it + 2).toByte() }
        val record254 = PasswordRestoreEncoder.encodeRecord(254, blob111, count = 255)
        assertEquals(116, record254.size)
        assertArrayEquals(
            byteArrayOf(1, 7, 0xFE.toByte(), 0x00, 111),
            record254.copyOfRange(0, 5)
        )
        assertTrue(record254.size <= 168)
        for ((slot, blob, count) in listOf(
            Triple(255, blob41, 255),
            Triple(0, blob41, 0),
            Triple(-1, blob41, 255),
            Triple(0, ByteArray(40), 255),
            Triple(0, ByteArray(112), 255)
        )) {
            try {
                PasswordRestoreEncoder.encodeRecord(slot, blob, count)
                throw AssertionError("expected rejection slot=$slot len=${blob.size} count=$count")
            } catch (_: PasswordRestoreValidationException) {
            }
        }

        assertArrayEquals(
            byteArrayOf(1, 8, 8, 7, 6, 5, 4, 3, 2, 1),
            PasswordRestoreEncoder.encodeCommit(0x0102030405060708UL)
        )
        try {
            PasswordRestoreEncoder.encodeCommit(ULong.MAX_VALUE)
            throw AssertionError("expected rejection for UINT64_MAX commit")
        } catch (_: PasswordRestoreValidationException) {
        }
        assertArrayEquals(byteArrayOf(1, 9), PasswordRestoreEncoder.encodeAbort())
    }

    @Test
    fun resultParserMapsEveryStatusAndRejectsMalformedFrames() {
        for (status in PasswordRestoreStatus.entries) {
            val parsed = PasswordRestoreResultParser.parse(
                restoreResultBytes(PasswordRestoreOpcodes.RECORD, status, value = 0x1234),
                PasswordRestoreOpcodes.RECORD
            )
            assertTrue(parsed is PasswordRestoreParseResult.Parsed)
            val result = (parsed as PasswordRestoreParseResult.Parsed).result
            assertEquals(status, result.status)
            assertEquals(1, result.version)
            assertEquals(PasswordRestoreOpcodes.RECORD, result.opcode)
            assertEquals(0x1234, result.value)
            assertEquals(status == PasswordRestoreStatus.OK, result.isOk)
        }
        assertEquals(
            PasswordRestoreStatus.REVISION_STALE,
            PasswordRestoreStatus.fromCode(12)
        )
        assertEquals(PasswordRestoreStatus.REVISION_REQUIRED, PasswordRestoreStatus.fromCode(13))
        assertEquals(PasswordRestoreStatus.NOT_ACTIVE, PasswordRestoreStatus.fromCode(14))
        assertEquals(PasswordRestoreStatus.SEQUENCE, PasswordRestoreStatus.fromCode(15))
        assertEquals(PasswordRestoreStatus.INCOMPLETE, PasswordRestoreStatus.fromCode(16))
        assertEquals(PasswordRestoreStatus.FULL, PasswordRestoreStatus.fromCode(5))
        assertEquals(PasswordRestoreStatus.BUSY, PasswordRestoreStatus.fromCode(8))
        assertEquals(PasswordRestoreStatus.INTERNAL, PasswordRestoreStatus.fromCode(9))
        assertEquals(PasswordRestoreStatus.INVALID_ARG, PasswordRestoreStatus.fromCode(1))
        assertNull(PasswordRestoreStatus.fromCode(2))
        assertNull(PasswordRestoreStatus.fromCode(11))
        assertNull(PasswordRestoreStatus.fromCode(99))

        val invalidResults = listOf(
            restoreResultBytes(PasswordRestoreOpcodes.BEGIN, PasswordRestoreStatus.OK)
                .copyOf(7) to PasswordRestoreOpcodes.BEGIN,
            restoreResultBytes(PasswordRestoreOpcodes.BEGIN, PasswordRestoreStatus.OK)
                .plus(0) to PasswordRestoreOpcodes.BEGIN,
            byteArrayOf(2, 5, 0, 0, 0, 0, 0, 0) to PasswordRestoreOpcodes.BEGIN,
            restoreResultBytes(PasswordRestoreOpcodes.META, PasswordRestoreStatus.OK) to
                PasswordRestoreOpcodes.BEGIN,
            byteArrayOf(1, 5, 7, 0, 0, 0, 0, 0) to PasswordRestoreOpcodes.BEGIN,
            byteArrayOf(1, 5, 0, 1, 0, 0, 0, 0) to PasswordRestoreOpcodes.BEGIN,
            byteArrayOf(1, 5, 0, 0, 0, 0, 1, 0) to PasswordRestoreOpcodes.BEGIN,
            byteArrayOf(1, 5, 0, 0, 0, 0, 0, 1) to PasswordRestoreOpcodes.BEGIN,
            restoreResultBytes(PasswordRestoreOpcodes.BEGIN, PasswordRestoreStatus.OK) to 4
        )
        for ((bytes, expectedOpcode) in invalidResults) {
            val parsed = PasswordRestoreResultParser.parse(bytes, expectedOpcode)
            assertTrue("bytes=${bytes.toList()}", parsed is PasswordRestoreParseResult.Invalid)
        }
    }

    @Test
    fun clientZeroRecordSuccessSequenceHasNoAbort() = runBlocking {
        val transport = FakePasswordRestoreTransport()
        val meta = buildValidMeta()
        val outcome = PasswordRestoreClient(transport).restore(
            request(revision = 7UL, keyboardRevision = 3UL, records = emptyList(), meta = meta)
        )
        assertTrue(outcome is PasswordRestoreOutcome.Committed)
        val committed = outcome as PasswordRestoreOutcome.Committed
        assertEquals(0, committed.count)
        assertEquals(7UL, committed.revision)
        assertEquals(3, transport.frames.size)
        assertArrayEquals(PasswordRestoreEncoder.encodeBegin(0, 7UL), transport.frames[0])
        assertArrayEquals(PasswordRestoreEncoder.encodeMeta(meta), transport.frames[1])
        assertArrayEquals(PasswordRestoreEncoder.encodeCommit(7UL), transport.frames[2])
        assertFalse(transport.frames.any { it[1].toInt() == PasswordRestoreOpcodes.ABORT })
        assertEquals(3, transport.writeCalls)
        assertEquals(3, transport.readCalls)
    }

    @Test
    fun clientTwoRecordSuccessSequenceMatchesExactFramesAndValues() = runBlocking {
        val transport = FakePasswordRestoreTransport()
        val meta = buildValidMeta()
        val records = listOf(buildValidRecord("Alpha"), buildValidRecord("Mail"))
        val outcome = PasswordRestoreClient(transport).restore(
            request(revision = 11UL, keyboardRevision = 10UL, records = records, meta = meta)
        )
        assertTrue(outcome is PasswordRestoreOutcome.Committed)
        assertEquals(2, (outcome as PasswordRestoreOutcome.Committed).count)
        assertEquals(11UL, outcome.revision)
        assertEquals(5, transport.frames.size)
        assertArrayEquals(PasswordRestoreEncoder.encodeBegin(2, 11UL), transport.frames[0])
        assertArrayEquals(PasswordRestoreEncoder.encodeMeta(meta), transport.frames[1])
        assertArrayEquals(
            PasswordRestoreEncoder.encodeRecord(0, records[0].rawRecord, 2),
            transport.frames[2]
        )
        assertArrayEquals(
            PasswordRestoreEncoder.encodeRecord(1, records[1].rawRecord, 2),
            transport.frames[3]
        )
        assertArrayEquals(PasswordRestoreEncoder.encodeCommit(11UL), transport.frames[4])
        assertFalse(transport.frames.any { it[1].toInt() == PasswordRestoreOpcodes.ABORT })
        assertEquals(5, transport.writeCalls)
        assertEquals(5, transport.readCalls)
    }

    @Test
    fun clientFailureAtEveryStageSendsAbortAndStopsWithoutCommit() = runBlocking {
        data class Case(
            val opcode: Int,
            val status: PasswordRestoreStatus,
            val expectedStage: PasswordRestoreStage
        )
        val cases = listOf(
            Case(PasswordRestoreOpcodes.BEGIN, PasswordRestoreStatus.REVISION_STALE, PasswordRestoreStage.BEGIN),
            Case(PasswordRestoreOpcodes.BEGIN, PasswordRestoreStatus.REVISION_REQUIRED, PasswordRestoreStage.BEGIN),
            Case(PasswordRestoreOpcodes.META, PasswordRestoreStatus.INVALID_ARG, PasswordRestoreStage.META),
            Case(PasswordRestoreOpcodes.META, PasswordRestoreStatus.NOT_ACTIVE, PasswordRestoreStage.META),
            Case(PasswordRestoreOpcodes.RECORD, PasswordRestoreStatus.SEQUENCE, PasswordRestoreStage.RECORD),
            Case(PasswordRestoreOpcodes.RECORD, PasswordRestoreStatus.FULL, PasswordRestoreStage.RECORD),
            Case(PasswordRestoreOpcodes.COMMIT, PasswordRestoreStatus.INCOMPLETE, PasswordRestoreStage.COMMIT),
            Case(PasswordRestoreOpcodes.COMMIT, PasswordRestoreStatus.INTERNAL, PasswordRestoreStage.COMMIT),
            Case(PasswordRestoreOpcodes.COMMIT, PasswordRestoreStatus.BUSY, PasswordRestoreStage.COMMIT)
        )
        for (case in cases) {
            val transport = FakePasswordRestoreTransport(
                statusFor = { opcode ->
                    if (opcode == case.opcode) case.status else PasswordRestoreStatus.OK
                }
            )
            val outcome = PasswordRestoreClient(transport).restore(request())
            assertTrue("case=$case outcome=$outcome", outcome is PasswordRestoreOutcome.Failed)
            outcome as PasswordRestoreOutcome.Failed
            assertEquals(case.expectedStage, outcome.stage)
            assertEquals(case.status, outcome.status)
            assertTrue(outcome.message.isNotBlank())
            assertTrue(
                "expected abort last for $case frames=${transport.frames.map { it[1].toInt() }}",
                transport.frames.last()[1].toInt() == PasswordRestoreOpcodes.ABORT
            )
            val commitSends = transport.frames.count {
                it[1].toInt() == PasswordRestoreOpcodes.COMMIT
            }
            if (case.opcode == PasswordRestoreOpcodes.COMMIT) {
                assertEquals(1, commitSends)
            } else {
                assertEquals(0, commitSends)
            }
            val aborts = transport.frames.count {
                it[1].toInt() == PasswordRestoreOpcodes.ABORT
            }
            assertEquals(1, aborts)
            // ABORT also reads its 8-byte result before returning.
            assertEquals(transport.writeCalls, transport.readCalls)
        }
    }

    @Test
    fun clientTransportFailureMalformedResultAndAbortFailurePreserveOriginalError() = runBlocking {
        val writeFailTransport = FakePasswordRestoreTransport(
            writeFailureFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.META) {
                    PasswordRestoreException.TransportFailure("write failed", status = 3)
                } else {
                    null
                }
            }
        )
        val writeFail = PasswordRestoreClient(writeFailTransport).restore(request())
        assertTrue(writeFail is PasswordRestoreOutcome.Failed)
        writeFail as PasswordRestoreOutcome.Failed
        assertEquals(PasswordRestoreStage.META, writeFail.stage)
        assertTrue(writeFail.requiresRefresh)
        assertTrue(writeFail.message.contains("unknown", ignoreCase = true))
        assertTrue(writeFailTransport.frames.last()[1].toInt() == PasswordRestoreOpcodes.ABORT)
        assertEquals(2, writeFailTransport.readCalls)
        assertFalse(writeFailTransport.frames.any {
            it[1].toInt() == PasswordRestoreOpcodes.COMMIT
        })

        val readFailTransport = FakePasswordRestoreTransport(
            readFailureFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.RECORD) {
                    PasswordRestoreException.Timeout()
                } else {
                    null
                }
            }
        )
        val readFail = PasswordRestoreClient(readFailTransport).restore(request())
        assertTrue(readFail is PasswordRestoreOutcome.Failed)
        readFail as PasswordRestoreOutcome.Failed
        assertEquals(PasswordRestoreStage.RECORD, readFail.stage)
        assertTrue(readFail.requiresRefresh)
        assertTrue(readFailTransport.frames.last()[1].toInt() == PasswordRestoreOpcodes.ABORT)
        assertEquals(readFailTransport.writeCalls, readFailTransport.readCalls)
        assertFalse(readFailTransport.frames.any {
            it[1].toInt() == PasswordRestoreOpcodes.COMMIT
        })

        val malformedTransport = FakePasswordRestoreTransport(
            resultOverrideFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.META) {
                    byteArrayOf(1, 6, 0, 0, 0, 0, 0)
                } else {
                    null
                }
            }
        )
        val malformed = PasswordRestoreClient(malformedTransport).restore(request())
        assertTrue(malformed is PasswordRestoreOutcome.Failed)
        malformed as PasswordRestoreOutcome.Failed
        assertEquals(PasswordRestoreStage.META, malformed.stage)
        assertTrue(malformed.requiresRefresh)
        assertTrue(malformed.message.contains("Invalid restore result"))
        assertTrue(malformedTransport.frames.last()[1].toInt() == PasswordRestoreOpcodes.ABORT)
        assertEquals(malformedTransport.writeCalls, malformedTransport.readCalls)

        // ABORT failure must not mask the original write failure.
        val abortFailsTransport = FakePasswordRestoreTransport(
            writeFailureFor = { opcode ->
                when (opcode) {
                    PasswordRestoreOpcodes.META ->
                        PasswordRestoreException.TransportFailure("original failure")
                    PasswordRestoreOpcodes.ABORT ->
                        PasswordRestoreException.TransportFailure("abort failure")
                    else -> null
                }
            }
        )
        val abortFails = PasswordRestoreClient(abortFailsTransport).restore(request())
        assertTrue(abortFails is PasswordRestoreOutcome.Failed)
        abortFails as PasswordRestoreOutcome.Failed
        assertEquals(PasswordRestoreStage.META, abortFails.stage)
        assertTrue(abortFails.message.contains("original failure"))
        assertFalse(abortFails.message.contains("abort failure"))
    }

    @Test
    fun clientCancellationSendsAbortAndRethrowsCoroutineCancellation() = runBlocking {
        val transport = FakePasswordRestoreTransport(
            writeDelayFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.META) 10_000L else 0L
            }
        )
        var cancelled = false
        val job = launch {
            try {
                PasswordRestoreClient(transport).restore(request())
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        delay(100)
        job.cancelAndJoin()
        assertTrue(cancelled)
        assertTrue(
            "META then ABORT expected; frames=${transport.frames.map { it[1].toInt() }}",
            transport.frames.map { it[1].toInt() } ==
                listOf(
                    PasswordRestoreOpcodes.BEGIN,
                    PasswordRestoreOpcodes.META,
                    PasswordRestoreOpcodes.ABORT
                )
        )

        val cancelledTransport = FakePasswordRestoreTransport(
            writeFailureFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.RECORD) {
                    PasswordRestoreException.Cancelled()
                } else {
                    null
                }
            }
        )
        val outcome = PasswordRestoreClient(cancelledTransport).restore(request())
        assertTrue(outcome is PasswordRestoreOutcome.Cancelled)
        assertTrue(cancelledTransport.frames.last()[1].toInt() == PasswordRestoreOpcodes.ABORT)
        assertFalse(cancelledTransport.frames.any {
            it[1].toInt() == PasswordRestoreOpcodes.COMMIT
        })
    }

    @Test
    fun precheckAndMalformedBackupAreRejectedBeforeAnyTransportWrite() = runBlocking {
        val zeroTransport = FakePasswordRestoreTransport()
        val zeroRevision = PasswordRestoreClient(zeroTransport).restore(
            request(revision = 0UL, keyboardRevision = null)
        )
        assertTrue(zeroRevision is PasswordRestoreOutcome.Failed)
        assertEquals(
            PasswordRestoreStage.VALIDATION,
            (zeroRevision as PasswordRestoreOutcome.Failed).stage
        )
        assertTrue(zeroRevision.message.contains("greater than 0"))
        assertEquals(0, zeroTransport.writeCalls)
        assertEquals(0, zeroTransport.readCalls)

        val staleTransport = FakePasswordRestoreTransport()
        val notNewer = PasswordRestoreClient(staleTransport).restore(
            request(revision = 10UL, keyboardRevision = 10UL)
        )
        assertTrue(notNewer is PasswordRestoreOutcome.Failed)
        assertEquals(
            PasswordRestoreStage.VALIDATION,
            (notNewer as PasswordRestoreOutcome.Failed).stage
        )
        assertEquals(0, staleTransport.writeCalls)
        assertEquals(0, staleTransport.readCalls)

        val olderTransport = FakePasswordRestoreTransport()
        val older = PasswordRestoreClient(olderTransport).restore(
            request(revision = 9UL, keyboardRevision = 10UL)
        )
        assertTrue(older is PasswordRestoreOutcome.Failed)
        assertEquals(0, olderTransport.writeCalls)

        val maxTransport = FakePasswordRestoreTransport()
        val maxRev = PasswordRestoreClient(maxTransport).restore(
            request(revision = ULong.MAX_VALUE, keyboardRevision = 10UL)
        )
        assertTrue(maxRev is PasswordRestoreOutcome.Failed)
        assertEquals(0, maxTransport.writeCalls)

        val badMeta = buildValidMeta().copy(raw = ByteArray(83))
        val metaTransport = FakePasswordRestoreTransport()
        val metaRejected = PasswordRestoreClient(metaTransport).restore(
            request(meta = badMeta)
        )
        assertTrue(metaRejected is PasswordRestoreOutcome.Failed)
        assertEquals(0, metaTransport.writeCalls)

        val duplicateRecords = listOf(
            buildValidRecord("Alpha"),
            buildValidRecord("alpha")
        )
        val dupTransport = FakePasswordRestoreTransport()
        val dupRejected = PasswordRestoreClient(dupTransport).restore(
            request(records = duplicateRecords)
        )
        assertTrue(dupRejected is PasswordRestoreOutcome.Failed)
        assertEquals(0, dupTransport.writeCalls)

        val validRecord = buildValidRecord("Alpha")
        val badRecord = validRecord.copy(rawRecord = ByteArray(41))
        val recordTransport = FakePasswordRestoreTransport()
        val recordRejected = PasswordRestoreClient(recordTransport).restore(
            request(records = listOf(badRecord))
        )
        assertTrue(recordRejected is PasswordRestoreOutcome.Failed)
        assertEquals(0, recordTransport.writeCalls)
    }

    @Test
    fun clientSerializesConcurrentOperations() = runBlocking {
        val transport = FakePasswordRestoreTransport(
            writeDelayFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.BEGIN) 25L else 0L
            }
        )
        val client = PasswordRestoreClient(transport)
        val job1 = launch { client.restore(request(records = emptyList())) }
        val job2 = launch { client.restore(request(records = emptyList())) }
        job1.join()
        job2.join()
        assertEquals(1, transport.observedMaxConcurrent)
        assertEquals(6, transport.writeCalls)
        assertEquals(6, transport.readCalls)
    }

    @Test
    fun clientPreWireExceptionsDoNotAbortButPostWireFailuresDo() = runBlocking {
        val unsupportedTransport = FakePasswordRestoreTransport(
            writeFailureFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.BEGIN) {
                    PasswordRestoreException.Unsupported()
                } else {
                    null
                }
            }
        )
        val unsupported = PasswordRestoreClient(unsupportedTransport).restore(request())
        assertTrue(unsupported is PasswordRestoreOutcome.Unsupported)
        assertNoAbortOrRead(unsupportedTransport)

        for (failure in listOf(
            PasswordRestoreException.Disconnected(),
            PasswordRestoreException.MtuTooSmall("mtu too small")
        )) {
            val transport = FakePasswordRestoreTransport(
                writeFailureFor = { opcode ->
                    if (opcode == PasswordRestoreOpcodes.BEGIN) failure else null
                }
            )
            val outcome = PasswordRestoreClient(transport).restore(request())
            assertTrue("failure=$failure outcome=$outcome", outcome is PasswordRestoreOutcome.Failed)
            outcome as PasswordRestoreOutcome.Failed
            assertEquals(PasswordRestoreStage.BEGIN, outcome.stage)
            assertFalse(outcome.requiresRefresh)
            assertTrue(outcome.transportError)
            assertNoAbortOrRead(transport)
        }

        val abortCases: List<Pair<Exception, Boolean>> = listOf(
            PasswordRestoreException.Cancelled() to true,
            PasswordRestoreException.Timeout() to true,
            PasswordRestoreException.TransportFailure("io failure") to true,
            java.io.IOException("socket broke") to true
        )
        for ((failure, expectRefresh) in abortCases) {
            val transport = FakePasswordRestoreTransport(
                writeFailureFor = { opcode ->
                    if (opcode == PasswordRestoreOpcodes.BEGIN) failure else null
                }
            )
            val outcome = PasswordRestoreClient(transport).restore(request())
            if (failure is PasswordRestoreException.Cancelled) {
                assertTrue(outcome is PasswordRestoreOutcome.Cancelled)
            } else {
                assertTrue("failure=$failure outcome=$outcome", outcome is PasswordRestoreOutcome.Failed)
                outcome as PasswordRestoreOutcome.Failed
                assertEquals(expectRefresh, outcome.requiresRefresh)
                assertTrue(outcome.message.contains("unknown", ignoreCase = true))
            }
            assertTrue(
                "failure=$failure frames=${transport.frames.map { it[1].toInt() }}",
                transport.frames.last()[1].toInt() == PasswordRestoreOpcodes.ABORT
            )
            assertEquals(2, transport.writeCalls)
            // BEGIN write failed before any result read; ABORT write+result read.
            assertEquals(1, transport.readCalls)
            assertFalse(transport.frames.any {
                it[1].toInt() == PasswordRestoreOpcodes.COMMIT
            })
        }
    }

    private fun assertNoAbortOrRead(transport: FakePasswordRestoreTransport) {
        assertEquals(1, transport.writeCalls)
        assertEquals(0, transport.readCalls)
        assertEquals(1, transport.frames.size)
        assertTrue(transport.frames.none {
            it[1].toInt() == PasswordRestoreOpcodes.ABORT
        })
    }

    @Test
    fun clientAbortReadsAndToleratesBadAbortResultThenNextCommandWorks() = runBlocking {
        // Malformed ABORT result must not mask the original status failure, and
        // the result read keeps the E105 stream drained for a subsequent command.
        var failMetaOnce = true
        val transport = FakePasswordRestoreTransport(
            statusFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.META && failMetaOnce) {
                    failMetaOnce = false
                    PasswordRestoreStatus.INVALID_ARG
                } else {
                    PasswordRestoreStatus.OK
                }
            },
            resultOverrideFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.ABORT) {
                    byteArrayOf(1, 9, 0, 0, 0)
                } else {
                    null
                }
            }
        )
        val client = PasswordRestoreClient(transport)
        val first = client.restore(request())
        assertTrue(first is PasswordRestoreOutcome.Failed)
        assertEquals(PasswordRestoreStatus.INVALID_ARG, (first as PasswordRestoreOutcome.Failed).status)
        assertTrue(transport.frames.last()[1].toInt() == PasswordRestoreOpcodes.ABORT)
        assertEquals(transport.writeCalls, transport.readCalls)

        val second = client.restore(request())
        assertTrue(second is PasswordRestoreOutcome.Committed)
        assertEquals(PasswordRestoreOpcodes.COMMIT, transport.frames.last()[1].toInt())
        assertEquals(transport.writeCalls, transport.readCalls)
        assertEquals(1, transport.observedMaxConcurrent)

        val abortReadFailsTransport = FakePasswordRestoreTransport(
            writeFailureFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.META) {
                    PasswordRestoreException.TransportFailure("original write failure")
                } else {
                    null
                }
            },
            readFailureFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.ABORT) {
                    PasswordRestoreException.Timeout("abort read timeout")
                } else {
                    null
                }
            }
        )
        val abortReadFails = PasswordRestoreClient(abortReadFailsTransport).restore(request())
        assertTrue(abortReadFails is PasswordRestoreOutcome.Failed)
        abortReadFails as PasswordRestoreOutcome.Failed
        assertEquals(PasswordRestoreStage.META, abortReadFails.stage)
        assertTrue(abortReadFails.message.contains("original write failure"))
        assertFalse(abortReadFails.message.contains("abort read timeout"))
        assertTrue(abortReadFailsTransport.frames.last()[1].toInt() == PasswordRestoreOpcodes.ABORT)
        assertEquals(3, abortReadFailsTransport.writeCalls)
        assertEquals(2, abortReadFailsTransport.readCalls)
    }

    @Test
    fun clientCommitValueMismatchIsUnknownFailureAndAborts() = runBlocking {
        val records = listOf(buildValidRecord("Alpha"), buildValidRecord("Mail"))
        val transport = FakePasswordRestoreTransport(
            resultOverrideFor = { opcode ->
                if (opcode == PasswordRestoreOpcodes.COMMIT) {
                    restoreResultBytes(PasswordRestoreOpcodes.COMMIT, PasswordRestoreStatus.OK, value = 3)
                } else {
                    null
                }
            }
        )
        val outcome = PasswordRestoreClient(transport).restore(
            request(revision = 11UL, keyboardRevision = 10UL, records = records)
        )
        assertTrue(outcome is PasswordRestoreOutcome.Failed)
        outcome as PasswordRestoreOutcome.Failed
        assertEquals(PasswordRestoreStage.COMMIT, outcome.stage)
        assertEquals(PasswordRestoreStatus.OK, outcome.status)
        assertTrue(outcome.requiresRefresh)
        assertTrue(outcome.message.contains("Unexpected restore result value"))
        assertTrue(transport.frames.last()[1].toInt() == PasswordRestoreOpcodes.ABORT)
        assertEquals(transport.writeCalls, transport.readCalls)
        assertFalse(transport.frames.dropLast(1).any {
            it[1].toInt() == PasswordRestoreOpcodes.ABORT
        })
    }

    @Test
    fun adminExceptionMappingPreservesPreWireAndTransportKinds() {
        assertTrue(
            PasswordAdminException.Unsupported("no admin").toPasswordRestoreException()
                is PasswordRestoreException.Unsupported
        )
        assertTrue(
            PasswordAdminException.Disconnected("gone").toPasswordRestoreException()
                is PasswordRestoreException.Disconnected
        )
        assertTrue(
            PasswordAdminException.MtuTooSmall("mtu").toPasswordRestoreException()
                is PasswordRestoreException.MtuTooSmall
        )
        assertTrue(
            PasswordAdminException.Timeout("slow").toPasswordRestoreException()
                is PasswordRestoreException.Timeout
        )
        assertTrue(
            PasswordAdminException.Cancelled("stop").toPasswordRestoreException()
                is PasswordRestoreException.Cancelled
        )
        val transport = PasswordAdminException.TransportFailure(
            "write status",
            status = 3
        ).toPasswordRestoreException()
        assertTrue(transport is PasswordRestoreException.TransportFailure)
        transport as PasswordRestoreException.TransportFailure
        assertEquals("write status", transport.message)
        assertEquals(3, transport.status)
    }
}
