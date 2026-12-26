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
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakePasswordAdminTransport(
    var resultBytes: ByteArray = adminResultBytes(PasswordAdminOpcodes.ADD, PasswordAdminStatus.OK),
    var writeException: Exception? = null,
    var readException: Exception? = null,
    var writeDelayMs: Long = 0,
    var readDelayMs: Long = 0
) : PasswordAdminTransport {
    var writeCalls = 0
    var readCalls = 0
    val frames = mutableListOf<ByteArray>()
    private var activeOperations = 0
    var maxConcurrentOperations = 0

    override suspend fun writeCommand(frame: ByteArray) {
        writeCalls++
        activeOperations++
        maxConcurrentOperations = maxOf(maxConcurrentOperations, activeOperations)
        frames.add(frame.copyOf())
        try {
            if (writeDelayMs > 0) delay(writeDelayMs)
            writeException?.let { throw it }
        } catch (e: Throwable) {
            activeOperations--
            throw e
        }
    }

    override suspend fun readResult(): ByteArray {
        readCalls++
        try {
            if (readDelayMs > 0) delay(readDelayMs)
            readException?.let { throw it }
            return resultBytes.copyOf()
        } finally {
            activeOperations--
        }
    }
}

private fun adminResultBytes(
    opcode: Int,
    status: PasswordAdminStatus,
    lockout: Int = 0
): ByteArray = byteArrayOf(
    1,
    opcode.toByte(),
    status.code.toByte(),
    0,
    (lockout and 0xFF).toByte(),
    ((lockout shr 8) and 0xFF).toByte(),
    0,
    0
)

class PasswordAdminClientTest {

    private fun local(value: String = "loc12345"): ByteArray = value.toByteArray(Charsets.US_ASCII)

    @Test
    fun writesExactFrameOnceThenReadsAndParsesResult() = runBlocking {
        val transport = FakePasswordAdminTransport(
            resultBytes = adminResultBytes(PasswordAdminOpcodes.ADD, PasswordAdminStatus.OK)
        )
        val request = PasswordAdminRequest.addGenerate(local(), "  Wifi  ", 5, 16)
        val expected = PasswordAdminEncoder.encode(
            PasswordAdminRequest.addGenerate(local(), "  Wifi  ", 5, 16)
        )
        val outcome = PasswordAdminClient(transport).execute(request)
        assertTrue(outcome is PasswordAdminOutcome.Completed)
        val result = (outcome as PasswordAdminOutcome.Completed).result
        assertEquals(PasswordAdminStatus.OK, result.status)
        assertEquals(PasswordAdminOpcodes.ADD, result.opcode)
        assertEquals(1, transport.writeCalls)
        assertEquals(1, transport.readCalls)
        assertEquals(1, transport.frames.size)
        assertArrayEquals(expected, transport.frames[0])
        // Request secret buffers are zeroed after execution.
        assertTrue(request.localPassword.all { it.toInt() == 0 })
        assertTrue(request.secret.all { it.toInt() == 0 })
    }

    @Test
    fun validationFailureNeverTouchesTransportAndClearsSecrets() = runBlocking {
        val transport = FakePasswordAdminTransport()
        val request = PasswordAdminRequest(
            opcode = PasswordAdminOpcodes.ADD,
            mode = PasswordAdminLimits.MODE_MANUAL,
            localPassword = local(),
            newName = "Wifi",
            secret = local("bad") // too short
        )
        val outcome = PasswordAdminClient(transport).execute(request)
        assertTrue(outcome is PasswordAdminOutcome.Invalid)
        assertEquals(
            PasswordAdminValidationError.INVALID_SECRET,
            (outcome as PasswordAdminOutcome.Invalid).error
        )
        assertEquals(0, transport.writeCalls)
        assertEquals(0, transport.readCalls)
        assertTrue(request.localPassword.all { it.toInt() == 0 })
        assertTrue(request.secret.all { it.toInt() == 0 })

        val unsupportedOpcode = PasswordAdminRequest(
            opcode = 5, // hypothetical INPUT/typing opcode is rejected
            localPassword = local()
        )
        val unsupportedOutcome = PasswordAdminClient(transport).execute(unsupportedOpcode)
        assertTrue(unsupportedOutcome is PasswordAdminOutcome.Invalid)
        assertEquals(
            PasswordAdminValidationError.UNSUPPORTED_OPCODE,
            (unsupportedOutcome as PasswordAdminOutcome.Invalid).error
        )
        assertEquals(0, transport.writeCalls)
    }

    @Test
    fun unsupportedCharacteristicsReportUnsupportedWithoutRead() = runBlocking {
        val transport = FakePasswordAdminTransport(
            writeException = PasswordAdminException.Unsupported()
        )
        val outcome = PasswordAdminClient(transport).execute(
            PasswordAdminRequest.setup(local())
        )
        assertTrue(outcome is PasswordAdminOutcome.Unsupported)
        assertEquals(1, transport.writeCalls)
        assertEquals(0, transport.readCalls)
    }

    @Test
    fun writeTimeoutIsUnknownRequiresRefreshAndNeverRetriesWrite() = runBlocking {
        val transport = FakePasswordAdminTransport(
            writeException = PasswordAdminException.Timeout()
        )
        val outcome = PasswordAdminClient(transport).execute(
            PasswordAdminRequest.setup(local())
        )
        assertTrue(outcome is PasswordAdminOutcome.TransportError)
        outcome as PasswordAdminOutcome.TransportError
        assertTrue(outcome.requiresRefresh)
        assertTrue(outcome.message.contains("unknown", ignoreCase = true))
        assertTrue(outcome.message.contains("Refresh", ignoreCase = true))
        assertEquals(1, transport.writeCalls)
        assertEquals(0, transport.readCalls)
        assertEquals(1, transport.frames.size)
    }

    @Test
    fun writeTransportFailureAndDisconnectAndMtuOutcomes() = runBlocking {
        val failureTransport = FakePasswordAdminTransport(
            writeException = PasswordAdminException.TransportFailure("write failed", status = 3)
        )
        val failure = PasswordAdminClient(failureTransport).execute(
            PasswordAdminRequest.setup(local())
        ) as PasswordAdminOutcome.TransportError
        assertTrue(failure.requiresRefresh)
        assertEquals(1, failureTransport.writeCalls)

        val disconnectTransport = FakePasswordAdminTransport(
            writeException = PasswordAdminException.Disconnected()
        )
        val disconnect = PasswordAdminClient(disconnectTransport).execute(
            PasswordAdminRequest.setup(local())
        ) as PasswordAdminOutcome.TransportError
        assertFalse(disconnect.requiresRefresh)
        assertTrue(disconnect.message.contains("not connected"))
        assertEquals(1, disconnectTransport.writeCalls)

        val mtuTransport = FakePasswordAdminTransport(
            writeException = PasswordAdminException.MtuTooSmall("MTU too small")
        )
        val mtu = PasswordAdminClient(mtuTransport).execute(
            PasswordAdminRequest.setup(local())
        ) as PasswordAdminOutcome.TransportError
        assertFalse(mtu.requiresRefresh)
        assertTrue(mtu.message.contains("MTU"))
        assertEquals(1, mtuTransport.writeCalls)

        val cancelTransport = FakePasswordAdminTransport(
            writeException = PasswordAdminException.Cancelled()
        )
        val cancelled = PasswordAdminClient(cancelTransport).execute(
            PasswordAdminRequest.setup(local())
        )
        assertTrue(cancelled is PasswordAdminOutcome.Cancelled)
        assertEquals(1, cancelTransport.writeCalls)
    }

    @Test
    fun readTimeoutOrTransportErrorIsUnknownNoDuplicateWriteAndRequiresRefresh() = runBlocking {
        for (readException in listOf(
            PasswordAdminException.Timeout(),
            PasswordAdminException.TransportFailure("read failed"),
            PasswordAdminException.Disconnected(),
            PasswordAdminException.Unsupported(),
            PasswordAdminException.Cancelled()
        )) {
            val transport = FakePasswordAdminTransport(readException = readException)
            val outcome = PasswordAdminClient(transport).execute(
                PasswordAdminRequest.setup(local())
            )
            if (readException is PasswordAdminException.Cancelled) {
                assertTrue(outcome is PasswordAdminOutcome.Cancelled)
            } else {
                assertTrue("exception=$readException outcome=$outcome", outcome is PasswordAdminOutcome.TransportError)
                outcome as PasswordAdminOutcome.TransportError
                assertTrue(outcome.requiresRefresh)
                assertTrue(outcome.message.contains("Refresh", ignoreCase = true))
            }
            assertEquals(1, transport.writeCalls)
            assertEquals(1, transport.readCalls)
            assertEquals(1, transport.frames.size)
        }
    }

    @Test
    fun malformedResultIsUnknownRequiresRefreshAndNoRetry() = runBlocking {
        for (badResult in listOf(
            ByteArray(7),
            adminResultBytes(PasswordAdminOpcodes.UPDATE, PasswordAdminStatus.OK),
            byteArrayOf(2, 2, 0, 0, 0, 0, 0, 0),
            byteArrayOf(1, 2, 12, 0, 0, 0, 0, 0)
        )) {
            val transport = FakePasswordAdminTransport(resultBytes = badResult)
            val outcome = PasswordAdminClient(transport).execute(
                PasswordAdminRequest.addGenerate(local(), "Wifi", 1, 8)
            )
            assertTrue("badResult=${badResult.toList()} outcome=$outcome", outcome is PasswordAdminOutcome.TransportError)
            outcome as PasswordAdminOutcome.TransportError
            assertTrue(outcome.requiresRefresh)
            assertEquals(1, transport.writeCalls)
            assertEquals(1, transport.readCalls)
        }
    }

    @Test
    fun allFirmwareStatusesPropagateAsCompletedResults() = runBlocking {
        for (status in PasswordAdminStatus.entries) {
            val transport = FakePasswordAdminTransport(
                resultBytes = adminResultBytes(
                    PasswordAdminOpcodes.UPDATE,
                    status,
                    lockout = if (status == PasswordAdminStatus.LOCKED) 60 else 0
                )
            )
            val outcome = PasswordAdminClient(transport).execute(
                PasswordAdminRequest.updateReplaceGenerate(local(), "Old", 1, 8)
            )
            assertTrue(outcome is PasswordAdminOutcome.Completed)
            val result = (outcome as PasswordAdminOutcome.Completed).result
            assertEquals(status, result.status)
            assertEquals(PasswordAdminOpcodes.UPDATE, result.opcode)
            assertEquals(
                if (status == PasswordAdminStatus.LOCKED) 60 else 0,
                result.lockoutRemainingSeconds
            )
            assertEquals(1, transport.writeCalls)
            assertEquals(1, transport.readCalls)
        }
    }

    @Test
    fun manualSecretClearedFromRequestAndOutcomeCarriesNoSecret() = runBlocking {
        val transport = FakePasswordAdminTransport(
            resultBytes = adminResultBytes(PasswordAdminOpcodes.ADD, PasswordAdminStatus.DUPLICATE_NAME)
        )
        val request = PasswordAdminRequest.addManual(
            localPassword = local("localSecret1"),
            newName = "Wifi",
            secret = local("manualSecret1")
        )
        val outcome = PasswordAdminClient(transport).execute(request)
        assertTrue(request.localPassword.all { it.toInt() == 0 })
        assertTrue(request.secret.all { it.toInt() == 0 })
        outcome as PasswordAdminOutcome.Completed
        assertEquals(PasswordAdminStatus.DUPLICATE_NAME, outcome.result.status)
        val text = outcome.toString()
        assertFalse(text.contains("manualSecret1"))
        assertFalse(text.contains("localSecret1"))
        // The write still contained the actual secrets before client cleanup.
        val frame = transport.frames.single()
        assertTrue(frame.toList().windowed(13).any { window ->
            window.map { (it.toInt() and 0xFF).toChar() }.joinToString("") == "manualSecret1"
        })
    }

    @Test
    fun concurrentCommandsAreSerialized() = runBlocking {
        val transport = FakePasswordAdminTransport(
            resultBytes = adminResultBytes(PasswordAdminOpcodes.ADD, PasswordAdminStatus.OK),
            writeDelayMs = 25,
            readDelayMs = 25
        )
        val client = PasswordAdminClient(transport)
        val first = PasswordAdminRequest.addGenerate(local(), "First", 1, 8)
        val second = PasswordAdminRequest.addGenerate(local(), "Second", 1, 8)
        val job1 = launch { client.execute(first) }
        val job2 = launch { client.execute(second) }
        job1.join()
        job2.join()
        assertEquals(2, transport.writeCalls)
        assertEquals(2, transport.readCalls)
        assertEquals(2, transport.frames.size)
        assertEquals(1, transport.maxConcurrentOperations)
        assertTrue(first.localPassword.all { it.toInt() == 0 })
        assertTrue(second.localPassword.all { it.toInt() == 0 })
    }

    @Test
    fun cancellationDuringWriteClearsSecretsIgnoresNoExtraWrites() = runBlocking {
        val transport = FakePasswordAdminTransport(writeDelayMs = 10_000)
        val client = PasswordAdminClient(transport)
        val request = PasswordAdminRequest.addManual(
            localPassword = local("localSecret1"),
            newName = "Wifi",
            secret = local("manualSecret1")
        )
        var outcome: PasswordAdminOutcome? = null
        val job = launch {
            try {
                outcome = client.execute(request)
            } catch (_: CancellationException) {
                // expected cancellation
            }
        }
        delay(75)
        job.cancelAndJoin()
        assertTrue(outcome == null)
        assertEquals(1, transport.writeCalls)
        assertEquals(0, transport.readCalls)
        assertTrue(request.localPassword.all { it.toInt() == 0 })
        assertTrue(request.secret.all { it.toInt() == 0 })
        assertEquals(1, transport.maxConcurrentOperations)
        // Cancellation must not trigger any automatic retry.
        delay(50)
        assertEquals(1, transport.writeCalls)
    }
}
