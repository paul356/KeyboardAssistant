// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import java.util.UUID

/**
 * Bounded timeout values for BLE GATT operations used by the keyboard sync
 * and update paths.
 *
 * A single sync attempt also has a fixed overall deadline
 * ([OVERALL_SYNC_TIMEOUT_MS]) so that a chain of individually timed-out
 * operations (or repeated retries/chunks) cannot keep the app on SYNCHING for
 * minutes. Normal chunked reads/writes proceed at BLE speed within that fixed
 * deadline: every individual offset-write/read/write operation (including each
 * chunk) gets a fresh per-operation watchdog rather than one timer spanning the
 * whole transfer.
 */
object GattSyncTimeouts {
    const val BOND_TIMEOUT_MS = 10_000L
    const val CONNECTION_TIMEOUT_MS = 5_000L
    const val MTU_TIMEOUT_MS = 5_000L
    const val DISCOVERY_TIMEOUT_MS = 8_000L
    const val OFFSET_WRITE_TIMEOUT_MS = 5_000L
    const val CHARACTERISTIC_READ_TIMEOUT_MS = 5_000L
    const val CHARACTERISTIC_WRITE_TIMEOUT_MS = 5_000L
    const val READ_RETRY_DELAY_MS = 1_000L
    const val LAYOUT_REFRESH_DELAY_MS = 500L
    const val OVERALL_SYNC_TIMEOUT_MS = 45_000L
    const val MAX_READ_RETRIES = 2
}

/**
 * Shared error-message helpers. Every sync timeout / missing-GATT-attribute
 * failure includes [STALE_GATT_HINT] so the user gets the same actionable
 * recovery instructions (the keyboard's cached GATT database may be stale
 * after a firmware upgrade until Android forgets/unpairs and re-pairs it).
 */
object GattSyncErrors {
    const val STALE_GATT_HINT: String =
        "The keyboard's GATT database may be stale after a firmware upgrade. " +
            "In Android Bluetooth settings, forget/unpair the keyboard, clear the keyboard's bond, " +
            "re-pair it (turn Bluetooth off and on if needed), then retry sync."

    fun staleGatt(detail: String): String = "$detail $STALE_GATT_HINT"

    fun timeout(operation: String, timeoutMs: Long): String =
        staleGatt("$operation timed out after $timeoutMs ms.")

    fun overallSyncTimeout(timeoutMs: Long): String =
        staleGatt("Keyboard sync timed out after $timeoutMs ms.")

    fun missingService(serviceUuid: String = "0x181C"): String =
        staleGatt("Required GATT service $serviceUuid was not found after service discovery.")

    fun missingCharacteristic(name: String): String =
        staleGatt("Required GATT characteristic $name was not found after service discovery.")

    fun operationFailed(operation: String, detail: String): String =
        staleGatt("$operation failed ($detail).")

    fun retriesExhausted(operation: String, maxRetries: Int, detail: String): String =
        staleGatt("$operation failed after $maxRetries retries ($detail).")

    fun pairingRequired(operation: String, status: Int): String =
        staleGatt("$operation failed: Bluetooth authentication/encryption is required (status=$status).")

    fun syncDisconnect(): String =
        staleGatt("Bluetooth connection was lost during sync.")

    /**
     * Returns a stale-GATT error message only when the unexpected disconnect
     * interrupted an active sync attempt; otherwise null means ordinary
     * [BleConnectionState.Disconnected] handling applies.
     */
    fun syncDisconnectErrorIfActive(syncWasActive: Boolean): String? =
        if (syncWasActive) syncDisconnect() else null
}

/**
 * Required GATT characteristic selection for a sync attempt. Read-only sync
 * must not require update/write characteristics, because firmware without
 * layout/macro write support is still readable.
 */
object GattSyncRequirements {
    fun requiredCharacteristics(
        layoutUuid: UUID,
        layoutOffsetUuid: UUID,
        keycodesUuid: UUID,
        keycodesOffsetUuid: UUID,
        macroCharUuid: UUID,
        macroOffsetUuid: UUID,
        layoutUpdateUuid: UUID,
        macroIdUuid: UUID,
        macroUpdateUuid: UUID,
        pendingLayoutUpdate: Boolean,
        pendingMacroUpdates: Boolean
    ): List<Pair<String, UUID>> {
        val required = mutableListOf(
            "layout (0xDEF1)" to layoutUuid,
            "layout offset (0xDEF2)" to layoutOffsetUuid,
            "keycodes (0xDEF3)" to keycodesUuid,
            "keycodes offset (0xDEF4)" to keycodesOffsetUuid,
            "macro content (0xE002)" to macroCharUuid,
            "macro offset (0xE003)" to macroOffsetUuid
        )
        if (pendingLayoutUpdate) {
            required += "layout update (0xDFF1)" to layoutUpdateUuid
        }
        if (pendingMacroUpdates) {
            required += "macro ID (0xE001)" to macroIdUuid
            required += "macro update (0xE004)" to macroUpdateUuid
        }
        return required
    }
}

/** Handle for cancelling exactly one scheduled timeout. */
fun interface GattTimeoutHandle {
    fun cancel()
}

/** Scheduler abstraction so timeout logic can be tested without Android's Handler. */
fun interface GattTimeoutScheduler {
    fun schedule(delayMs: Long, action: () -> Unit): GattTimeoutHandle
}

/**
 * A single cancellable timeout slot. Each slot owns only its own scheduled
 * callback, so cancelling one slot never cancels another operation's timer.
 */
class GattTimeoutSlot(private val scheduler: GattTimeoutScheduler) {
    private var handle: GattTimeoutHandle? = null
    private var slotGeneration = 0L
    private var fired = false

    fun schedule(delayMs: Long, onTimeout: () -> Unit) {
        cancel()
        val generation = slotGeneration
        fired = false
        var scheduled: GattTimeoutHandle? = null
        scheduled = scheduler.schedule(delayMs) {
            if (generation != slotGeneration || fired) return@schedule
            if (handle !== scheduled) return@schedule
            fired = true
            handle = null
            onTimeout()
        }
        if (generation == slotGeneration && !fired) {
            handle = scheduled
        } else {
            scheduled?.cancel()
        }
    }

    fun cancel() {
        slotGeneration++
        fired = false
        handle?.cancel()
        handle = null
    }

    val isScheduled: Boolean
        get() = handle != null && !fired
}

/** Bounded retry counter with deterministic exhaustion. */
class GattRetryBudget(val maxRetries: Int) {
    init {
        require(maxRetries >= 0) { "maxRetries must be >= 0" }
    }

    var used: Int = 0
        private set

    val retriesRemaining: Int
        get() = (maxRetries - used).coerceAtLeast(0)

    fun reset() {
        used = 0
    }

    /** Returns true and consumes one retry if budget remains; false when exhausted. */
    fun consumeRetry(): Boolean {
        if (used >= maxRetries) return false
        used++
        return true
    }
}

/**
 * Generation-token and timeout coordinator for one bounded GATT sync attempt.
 *
 * - [beginAttempt] starts a new generation, cancels old timers, and arms the
 *   overall sync deadline.
 * - [startOperation] arms a per-operation watchdog and returns a token; the
 *   callback for that operation must call [completeOperation] with the token.
 * - Timeouts remove the token before failing or invoking [onTimeout], so a late
 *   or duplicate GATT callback for the expired operation is rejected and
 *   cannot advance state or complete a newer attempt.
 * - [completeSuccess] cancels the watchdogs for a finished attempt.
 * - [failCurrent] / default operation timeouts transition the attempt to
 *   failure deterministically at most once.
 */
class GattSyncWatchdog(
    private val scheduler: GattTimeoutScheduler,
    private val overallTimeoutMs: Long = GattSyncTimeouts.OVERALL_SYNC_TIMEOUT_MS,
    private val onFailure: (String) -> Unit
) {
    data class OperationToken(val generation: Long, val operationId: Long)

    private var generation = 0L
    private var active = false
    private var nextOperationId = 0L
    private val operationTimers = mutableMapOf<OperationToken, GattTimeoutSlot>()
    private val overallTimer = GattTimeoutSlot(scheduler)
    private val delayTimer = GattTimeoutSlot(scheduler)

    val isActive: Boolean
        get() = active

    fun currentGeneration(): Long = generation

    fun isAttemptActive(attemptGeneration: Long): Boolean =
        active && generation == attemptGeneration

    fun beginAttempt(): Long {
        cancelTimers()
        active = false
        generation++
        nextOperationId = 0L
        active = true
        val newGeneration = generation
        overallTimer.schedule(overallTimeoutMs) {
            if (isAttemptActive(newGeneration)) {
                transitionFailure(GattSyncErrors.overallSyncTimeout(overallTimeoutMs))
            }
        }
        return newGeneration
    }

    /**
     * Arms an operation watchdog. If [onTimeout] is null the timeout directly
     * fails the sync attempt with the standard timeout message. If [onTimeout]
     * is supplied the token is invalidated first and the caller must either
     * retry with a new operation token or fail the attempt.
     */
    fun startOperation(
        attemptGeneration: Long,
        name: String,
        timeoutMs: Long,
        onTimeout: ((OperationToken) -> Unit)? = null
    ): OperationToken? {
        if (!isAttemptActive(attemptGeneration)) return null
        val token = OperationToken(attemptGeneration, ++nextOperationId)
        val slot = GattTimeoutSlot(scheduler)
        operationTimers[token] = slot
        slot.schedule(timeoutMs) {
            if (!isAttemptActive(attemptGeneration)) return@schedule
            if (operationTimers[token] !== slot) return@schedule
            operationTimers.remove(token)
            if (onTimeout != null) {
                onTimeout(token)
            } else {
                transitionFailure(GattSyncErrors.timeout(name, timeoutMs))
            }
        }
        return token
    }

    /**
     * Completes an operation whose callback arrived in time. Returns false for
     * stale tokens (timed out, failed, cancelled, or older generation).
     */
    fun completeOperation(token: OperationToken): Boolean {
        if (!isAttemptActive(token.generation)) return false
        val slot = operationTimers.remove(token) ?: return false
        slot.cancel()
        return true
    }

    fun cancelOperation(token: OperationToken) {
        operationTimers.remove(token)?.cancel()
    }

    fun failOperation(token: OperationToken, message: String): Boolean {
        if (!isAttemptActive(token.generation)) return false
        val slot = operationTimers.remove(token) ?: return false
        slot.cancel()
        transitionFailure(message)
        return true
    }

    /** Schedules a cancellable delay (read retry / layout refresh) inside the attempt. */
    fun scheduleAttemptDelay(
        attemptGeneration: Long,
        delayMs: Long,
        onDelay: () -> Unit
    ): Boolean {
        if (!isAttemptActive(attemptGeneration)) return false
        delayTimer.schedule(delayMs) {
            if (isAttemptActive(attemptGeneration)) onDelay()
        }
        return true
    }

    fun cancelDelay() {
        delayTimer.cancel()
    }

    fun failCurrent(message: String): Boolean {
        if (!active) return false
        transitionFailure(message)
        return true
    }

    fun completeSuccess(attemptGeneration: Long): Boolean {
        if (!isAttemptActive(attemptGeneration)) return false
        active = false
        cancelTimers()
        return true
    }

    /** Cancels all timers without firing [onFailure] (disconnect/reset path). */
    fun cancel() {
        active = false
        cancelTimers()
    }

    private fun transitionFailure(message: String) {
        if (!active) return
        active = false
        cancelTimers()
        onFailure(message)
    }

    private fun cancelTimers() {
        overallTimer.cancel()
        delayTimer.cancel()
        operationTimers.values.forEach { it.cancel() }
        operationTimers.clear()
    }
}
