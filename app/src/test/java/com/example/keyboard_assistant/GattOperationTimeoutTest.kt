// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class GattOperationTimeoutTest {

    private class FakeTimeoutScheduler : GattTimeoutScheduler {
        private data class Task(
            val dueAt: Long,
            val order: Long,
            val action: () -> Unit
        ) : GattTimeoutHandle {
            var cancelled = false
            override fun cancel() {
                cancelled = true
            }
        }

        private var now = 0L
        private var nextOrder = 0L
        private val tasks = mutableListOf<Task>()

        override fun schedule(delayMs: Long, action: () -> Unit): GattTimeoutHandle {
            val task = Task(now + delayMs, nextOrder++, action)
            tasks += task
            return task
        }

        fun advanceBy(durationMs: Long) {
            val target = now + durationMs
            while (true) {
                val next = tasks
                    .filter { !it.cancelled && it.dueAt <= target }
                    .minWithOrNull(compareBy<Task>({ it.dueAt }, { it.order }))
                    ?: break
                tasks.remove(next)
                now = next.dueAt
                next.action()
            }
            now = target
        }

        fun pendingCount(): Int = tasks.count { !it.cancelled }
    }

    private class SyncForDelayScheduler(
        private val syncDelayMs: Long
    ) : GattTimeoutScheduler {
        private val delegate = FakeTimeoutScheduler()
        var immediateSchedules = 0
            private set

        override fun schedule(delayMs: Long, action: () -> Unit): GattTimeoutHandle {
            if (delayMs == syncDelayMs) {
                immediateSchedules++
                action()
                return GattTimeoutHandle { }
            }
            return delegate.schedule(delayMs, action)
        }

        fun pendingCount(): Int = delegate.pendingCount()
    }

    @Test
    fun operationTimeoutFiresAndTransitionsFailureOnce() {
        val scheduler = FakeTimeoutScheduler()
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 60_000L,
            onFailure = { failures += it }
        )

        val generation = watchdog.beginAttempt()
        val token = watchdog.startOperation(generation, "Reading layout (0xDEF1)", 5_000L)
        assertNotNull(token)

        scheduler.advanceBy(4_999L)
        assertTrue(failures.isEmpty())

        scheduler.advanceBy(1L)
        assertEquals(1, failures.size)
        assertTrue(failures[0].contains("Reading layout (0xDEF1) timed out after 5000 ms"))
        assertTrue(failures[0].contains(GattSyncErrors.STALE_GATT_HINT))
        assertFalse(watchdog.isActive)

        // The expired token cannot complete, and duplicate failure paths are ignored.
        assertFalse(watchdog.completeOperation(token!!))
        assertFalse(watchdog.failCurrent("duplicate failure"))
        scheduler.advanceBy(120_000L)
        assertEquals(1, failures.size)
    }

    @Test
    fun lateCallbackAfterTimeoutIsIgnored() {
        val scheduler = FakeTimeoutScheduler()
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 60_000L,
            onFailure = { failures += it }
        )

        val generation = watchdog.beginAttempt()
        var timedOutToken: GattSyncWatchdog.OperationToken? = null
        val token = watchdog.startOperation(generation, "Reading layout", 5_000L) {
            timedOutToken = it
        }!!
        scheduler.advanceBy(5_000L)

        assertEquals(token, timedOutToken)
        assertTrue(watchdog.isAttemptActive(generation))
        // Late callback from the timed-out operation must be rejected.
        assertFalse(watchdog.completeOperation(token))
        assertFalse(watchdog.completeOperation(token))
        assertTrue(failures.isEmpty())

        // A fresh operation after the timeout can still complete normally.
        val retryToken = watchdog.startOperation(generation, "Reading layout retry", 5_000L)!!
        assertTrue(watchdog.completeOperation(retryToken))
        assertFalse(watchdog.completeOperation(retryToken))
        assertTrue(failures.isEmpty())
    }

    @Test
    fun retryBudgetExhaustionTriggersFailure() {
        val scheduler = FakeTimeoutScheduler()
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 60_000L,
            onFailure = { failures += it }
        )
        val budget = GattRetryBudget(GattSyncTimeouts.MAX_READ_RETRIES)
        var timeoutCount = 0

        val generation = watchdog.beginAttempt()
        fun armRead() {
            val token = watchdog.startOperation(generation, "Reading layout", 5_000L) {
                timeoutCount++
                if (budget.consumeRetry()) {
                    armRead()
                } else {
                    watchdog.failCurrent(
                        GattSyncErrors.retriesExhausted(
                            "Reading layout",
                            GattSyncTimeouts.MAX_READ_RETRIES,
                            "read timed out"
                        )
                    )
                }
            }
            assertNotNull(token)
        }
        armRead()

        scheduler.advanceBy(5_000L)
        assertEquals(1, timeoutCount)
        assertEquals(1, budget.used)
        assertTrue(failures.isEmpty())

        scheduler.advanceBy(5_000L)
        assertEquals(2, timeoutCount)
        assertEquals(2, budget.used)
        assertTrue(failures.isEmpty())

        scheduler.advanceBy(5_000L)
        assertEquals(3, timeoutCount)
        assertFalse(budget.consumeRetry())
        assertEquals(1, failures.size)
        assertTrue(failures[0].contains("failed after 2 retries"))
        assertTrue(failures[0].contains(GattSyncErrors.STALE_GATT_HINT))
        assertFalse(watchdog.isActive)
    }

    @Test
    fun staleCallbacksFromPreviousAttemptDoNotCompleteNewAttempt() {
        val scheduler = FakeTimeoutScheduler()
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 60_000L,
            onFailure = { failures += it }
        )

        val firstGeneration = watchdog.beginAttempt()
        val firstToken = watchdog.startOperation(firstGeneration, "Reading layout", 5_000L)!!
        val secondGeneration = watchdog.beginAttempt()
        assertNotEquals(firstGeneration, secondGeneration)

        val secondToken = watchdog.startOperation(secondGeneration, "Reading layout", 5_000L)!!

        // Old generation token/callback must not complete the new attempt.
        assertFalse(watchdog.completeOperation(firstToken))
        assertTrue(watchdog.isAttemptActive(secondGeneration))

        // Old generation timeout must not have survived beginAttempt.
        scheduler.advanceBy(5_000L)
        assertEquals(1, failures.size)
        assertTrue(failures[0].contains("Reading layout timed out"))
        assertFalse(watchdog.completeOperation(secondToken))
    }

    @Test
    fun scopedCancellationDoesNotCancelOtherTimers() {
        val scheduler = FakeTimeoutScheduler()
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 60_000L,
            onFailure = { failures += it }
        )

        val generation = watchdog.beginAttempt()
        val operationA = watchdog.startOperation(generation, "Offset write", 3_000L)!!
        val operationB = watchdog.startOperation(generation, "Characteristic read", 5_000L)!!

        assertTrue(watchdog.completeOperation(operationA))
        scheduler.advanceBy(3_000L)
        assertTrue(failures.isEmpty())

        scheduler.advanceBy(2_000L)
        assertEquals(1, failures.size)
        assertTrue(failures[0].contains("Characteristic read timed out"))

        // Separate timeout slots also cancel independently.
        val slotScheduler = FakeTimeoutScheduler()
        val slotA = GattTimeoutSlot(slotScheduler)
        val slotB = GattTimeoutSlot(slotScheduler)
        var firedA = 0
        var firedB = 0
        slotA.schedule(1_000L) { firedA++ }
        slotB.schedule(1_000L) { firedB++ }
        slotA.cancel()
        slotScheduler.advanceBy(1_000L)
        assertEquals(0, firedA)
        assertEquals(1, firedB)
    }

    @Test
    fun overallSyncDeadlineTriggersFailureWhenOperationsKeepStalling() {
        val scheduler = FakeTimeoutScheduler()
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 15_000L,
            onFailure = { failures += it }
        )

        val generation = watchdog.beginAttempt()
        fun armStallingOperation() {
            val token = watchdog.startOperation(generation, "Reading layout", 5_000L) {
                if (watchdog.isAttemptActive(generation)) {
                    armStallingOperation()
                }
            }
            assertNotNull(token)
        }
        armStallingOperation()

        scheduler.advanceBy(5_000L)
        scheduler.advanceBy(5_000L)
        assertTrue(failures.isEmpty())
        scheduler.advanceBy(4_999L)
        assertTrue(failures.isEmpty())
        scheduler.advanceBy(1L)

        assertEquals(1, failures.size)
        assertEquals(
            GattSyncErrors.overallSyncTimeout(15_000L),
            failures[0]
        )
        assertFalse(watchdog.isActive)
        scheduler.advanceBy(60_000L)
        assertEquals(1, failures.size)
    }

    @Test
    fun successCancelsWatchdogAndPendingTimers() {
        val scheduler = FakeTimeoutScheduler()
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 15_000L,
            onFailure = { failures += it }
        )

        val generation = watchdog.beginAttempt()
        val token = watchdog.startOperation(generation, "Reading layout", 5_000L)!!
        assertTrue(watchdog.completeOperation(token))
        assertTrue(watchdog.completeSuccess(generation))
        assertFalse(watchdog.isActive)
        assertEquals(0, scheduler.pendingCount())

        scheduler.advanceBy(120_000L)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun missingCharacteristicProducesActionableStaleGattMessage() {
        val message = GattSyncErrors.missingCharacteristic("layout (0xDEF1)")
        assertTrue(message.contains("Required GATT characteristic layout (0xDEF1)"))
        assertTrue(message.contains("GATT database may be stale"))
        assertTrue(message.contains("firmware upgrade"))
        assertTrue(message.contains("Android Bluetooth settings"))
        assertTrue(message.contains("forget/unpair"))
        assertTrue(message.contains("clear the keyboard's bond"))
        assertTrue(message.contains("re-pair"))
        assertTrue(message.contains("turn Bluetooth off and on"))
        assertTrue(message.contains("retry sync"))
    }

    @Test
    fun allSyncFailureHelperMessagesIncludeStaleCacheHint() {
        val messages = listOf(
            GattSyncErrors.staleGatt("detail"),
            GattSyncErrors.timeout("GATT service discovery", 8_000L),
            GattSyncErrors.overallSyncTimeout(GattSyncTimeouts.OVERALL_SYNC_TIMEOUT_MS),
            GattSyncErrors.missingService(),
            GattSyncErrors.missingCharacteristic("keycodes (0xDEF3)"),
            GattSyncErrors.operationFailed("Writing layout update chunk", "status=133"),
            GattSyncErrors.retriesExhausted("Reading layout (0xDEF1)", 2, "read timed out"),
            GattSyncErrors.pairingRequired("Reading layout (0xDEF1)", 5),
            GattSyncErrors.syncDisconnect()
        )
        for (message in messages) {
            assertTrue(message, message.contains(GattSyncErrors.STALE_GATT_HINT))
            assertTrue(message, message.contains("forget/unpair"))
            assertTrue(message, message.contains("re-pair"))
        }
    }

    @Test
    fun unexpectedDisconnectErrorsOnlyWhenSyncWasActive() {
        assertNull(GattSyncErrors.syncDisconnectErrorIfActive(false))

        val message = GattSyncErrors.syncDisconnectErrorIfActive(true)
        assertNotNull(message)
        assertTrue(message!!.contains("Bluetooth connection was lost during sync"))
        assertTrue(message.contains(GattSyncErrors.STALE_GATT_HINT))
    }

    @Test
    fun synchronousSchedulerOperationTimeoutFiresOnce() {
        val scheduler = SyncForDelayScheduler(5_000L)
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 60_000L,
            onFailure = { failures += it }
        )

        val generation = watchdog.beginAttempt()
        val token = watchdog.startOperation(generation, "Reading layout", 5_000L)

        assertEquals(1, scheduler.immediateSchedules)
        assertNotNull(token)
        assertEquals(1, failures.size)
        assertTrue(failures[0].contains("Reading layout timed out after 5000 ms"))
        assertTrue(failures[0].contains(GattSyncErrors.STALE_GATT_HINT))
        assertFalse(watchdog.isActive)

        assertFalse(watchdog.completeOperation(token!!))
        assertFalse(watchdog.completeOperation(token))
        assertFalse(watchdog.failCurrent("duplicate failure"))
        assertEquals(1, failures.size)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun synchronousSchedulerTimeoutCallbackFiresOnce() {
        val scheduler = SyncForDelayScheduler(5_000L)
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 60_000L,
            onFailure = { failures += it }
        )

        val generation = watchdog.beginAttempt()
        var timeoutCallbacks = 0
        val token = watchdog.startOperation(generation, "Reading layout", 5_000L) {
            timeoutCallbacks++
            watchdog.failCurrent("custom timeout failure")
        }

        assertEquals(1, scheduler.immediateSchedules)
        assertEquals(1, timeoutCallbacks)
        assertEquals(listOf("custom timeout failure"), failures)
        assertFalse(watchdog.isActive)
        assertFalse(watchdog.completeOperation(token!!))
        assertFalse(watchdog.failCurrent("duplicate failure"))
        assertEquals(1, timeoutCallbacks)
        assertEquals(1, failures.size)
    }

    @Test
    fun completedAndCancelledOperationsDoNotFireTimeouts() {
        val scheduler = FakeTimeoutScheduler()
        val failures = mutableListOf<String>()
        val watchdog = GattSyncWatchdog(
            scheduler = scheduler,
            overallTimeoutMs = 60_000L,
            onFailure = { failures += it }
        )

        val generation = watchdog.beginAttempt()
        val completed = watchdog.startOperation(generation, "Completed read", 5_000L)!!
        assertTrue(watchdog.completeOperation(completed))

        val cancelled = watchdog.startOperation(generation, "Cancelled write", 5_000L)!!
        watchdog.cancelOperation(cancelled)
        assertFalse(watchdog.completeOperation(cancelled))

        val failed = watchdog.startOperation(generation, "Failed operation", 5_000L)!!
        assertTrue(watchdog.failOperation(failed, "explicit operation failure"))
        assertEquals(listOf("explicit operation failure"), failures)

        scheduler.advanceBy(60_000L)
        assertEquals(1, failures.size)
        assertFalse(watchdog.completeOperation(completed))
        assertFalse(watchdog.completeOperation(failed))
    }

    private fun uuids(): Map<String, UUID> = mapOf(
        "layout" to UUID.fromString("0000def1-0000-1000-8000-00805f9b34fb"),
        "layoutOffset" to UUID.fromString("0000def2-0000-1000-8000-00805f9b34fb"),
        "keycodes" to UUID.fromString("0000def3-0000-1000-8000-00805f9b34fb"),
        "keycodesOffset" to UUID.fromString("0000def4-0000-1000-8000-00805f9b34fb"),
        "layoutUpdate" to UUID.fromString("0000dff1-0000-1000-8000-00805f9b34fb"),
        "macroId" to UUID.fromString("0000e001-0000-1000-8000-00805f9b34fb"),
        "macroChar" to UUID.fromString("0000e002-0000-1000-8000-00805f9b34fb"),
        "macroOffset" to UUID.fromString("0000e003-0000-1000-8000-00805f9b34fb"),
        "macroUpdate" to UUID.fromString("0000e004-0000-1000-8000-00805f9b34fb")
    )

    private fun requiredFor(
        pendingLayoutUpdate: Boolean,
        pendingMacroUpdates: Boolean
    ): List<Pair<String, UUID>> {
        val u = uuids()
        return GattSyncRequirements.requiredCharacteristics(
            layoutUuid = u.getValue("layout"),
            layoutOffsetUuid = u.getValue("layoutOffset"),
            keycodesUuid = u.getValue("keycodes"),
            keycodesOffsetUuid = u.getValue("keycodesOffset"),
            macroCharUuid = u.getValue("macroChar"),
            macroOffsetUuid = u.getValue("macroOffset"),
            layoutUpdateUuid = u.getValue("layoutUpdate"),
            macroIdUuid = u.getValue("macroId"),
            macroUpdateUuid = u.getValue("macroUpdate"),
            pendingLayoutUpdate = pendingLayoutUpdate,
            pendingMacroUpdates = pendingMacroUpdates
        )
    }

    @Test
    fun readOnlySyncDoesNotRequireWriteCharacteristics() {
        val u = uuids()
        val requiredUuids = requiredFor(
            pendingLayoutUpdate = false,
            pendingMacroUpdates = false
        ).map { it.second }.toSet()

        assertTrue(requiredUuids.contains(u.getValue("layout")))
        assertTrue(requiredUuids.contains(u.getValue("layoutOffset")))
        assertTrue(requiredUuids.contains(u.getValue("keycodes")))
        assertTrue(requiredUuids.contains(u.getValue("keycodesOffset")))
        assertTrue(requiredUuids.contains(u.getValue("macroChar")))
        assertTrue(requiredUuids.contains(u.getValue("macroOffset")))
        assertFalse(requiredUuids.contains(u.getValue("layoutUpdate")))
        assertFalse(requiredUuids.contains(u.getValue("macroId")))
        assertFalse(requiredUuids.contains(u.getValue("macroUpdate")))
    }

    @Test
    fun pendingLayoutUpdateRequiresLayoutUpdateCharacteristic() {
        val u = uuids()
        val requiredUuids = requiredFor(
            pendingLayoutUpdate = true,
            pendingMacroUpdates = false
        ).map { it.second }.toSet()

        assertTrue(requiredUuids.contains(u.getValue("layoutUpdate")))
        assertFalse(requiredUuids.contains(u.getValue("macroId")))
        assertFalse(requiredUuids.contains(u.getValue("macroUpdate")))
    }

    @Test
    fun pendingMacroUpdatesRequireMacroWriteCharacteristics() {
        val u = uuids()
        val requiredUuids = requiredFor(
            pendingLayoutUpdate = false,
            pendingMacroUpdates = true
        ).map { it.second }.toSet()

        assertTrue(requiredUuids.contains(u.getValue("macroId")))
        assertTrue(requiredUuids.contains(u.getValue("macroUpdate")))
        assertFalse(requiredUuids.contains(u.getValue("layoutUpdate")))
    }
}
