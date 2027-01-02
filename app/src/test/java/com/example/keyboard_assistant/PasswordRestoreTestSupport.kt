// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import kotlinx.coroutines.delay

internal fun restoreResultBytes(
    opcode: Int,
    status: PasswordRestoreStatus,
    value: Int = 0
): ByteArray = byteArrayOf(
    1,
    opcode.toByte(),
    status.code.toByte(),
    0,
    (value and 0xFF).toByte(),
    ((value shr 8) and 0xFF).toByte(),
    0,
    0
)

internal class FakePasswordRestoreTransport(
    var statusFor: (Int) -> PasswordRestoreStatus = { PasswordRestoreStatus.OK },
    var writeFailureFor: (Int) -> Exception? = { null },
    var readFailureFor: (Int) -> Exception? = { null },
    var resultOverrideFor: (Int) -> ByteArray? = { null },
    var writeDelayFor: (Int) -> Long = { 0 }
) : PasswordRestoreTransport {
    var writeCalls = 0
    var readCalls = 0
    val frames = mutableListOf<ByteArray>()
    private var currentOpcode = -1
    private var active = 0
    var observedMaxConcurrent = 0
        private set

    private fun countValue(): Int {
        val begin = frames.firstOrNull { (it[1].toInt() and 0xFF) == PasswordRestoreOpcodes.BEGIN }
        return if (begin == null) 0 else {
            (begin[2].toInt() and 0xFF) or ((begin[3].toInt() and 0xFF) shl 8)
        }
    }

    override suspend fun writeCommand(frame: ByteArray) {
        writeCalls++
        active++
        observedMaxConcurrent = maxOf(observedMaxConcurrent, active)
        try {
            frames.add(frame.copyOf())
            currentOpcode = frame[1].toInt() and 0xFF
            val delayMs = writeDelayFor(currentOpcode)
            if (delayMs > 0) delay(delayMs)
            writeFailureFor(currentOpcode)?.let { throw it }
        } catch (e: Throwable) {
            active--
            throw e
        }
        if (currentOpcode != PasswordRestoreOpcodes.RECORD &&
            currentOpcode != PasswordRestoreOpcodes.ABORT
        ) {
            active--
        }
    }

    override suspend fun readResult(): ByteArray {
        readCalls++
        val opcode = currentOpcode
        try {
            readFailureFor(opcode)?.let { throw it }
            resultOverrideFor(opcode)?.let { return it.copyOf() }
            val status = statusFor(opcode)
            val value = when (opcode) {
                PasswordRestoreOpcodes.BEGIN,
                PasswordRestoreOpcodes.META,
                PasswordRestoreOpcodes.ABORT -> 0
                PasswordRestoreOpcodes.RECORD -> {
                    val recordFrame = frames.last {
                        (it[1].toInt() and 0xFF) == PasswordRestoreOpcodes.RECORD
                    }
                    ((recordFrame[2].toInt() and 0xFF) or
                        ((recordFrame[3].toInt() and 0xFF) shl 8)) + 1
                }
                PasswordRestoreOpcodes.COMMIT -> countValue()
                else -> 0
            }
            return restoreResultBytes(opcode, status, value)
        } finally {
            if (opcode == PasswordRestoreOpcodes.RECORD ||
                opcode == PasswordRestoreOpcodes.ABORT
            ) {
                active--
            } else if (opcode == PasswordRestoreOpcodes.BEGIN ||
                opcode == PasswordRestoreOpcodes.META ||
                opcode == PasswordRestoreOpcodes.COMMIT
            ) {
                // active was already decremented after write for these opcodes.
            }
        }
    }
}
