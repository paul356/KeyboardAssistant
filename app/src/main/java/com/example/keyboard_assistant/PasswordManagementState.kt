// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

/** Client-side advisory/canonical name checks against loaded records. */
object PasswordManagementValidation {
    fun addNameError(
        newName: String,
        records: List<VaultRecord>
    ): PasswordAdminValidationError? {
        val result = PasswordNameRules.check(
            input = newName,
            existingNames = PasswordRecordNames.existingNames(records),
            ownName = null
        )
        return result.toAdminError()
    }

    fun renameNameError(
        newName: String,
        targetName: String,
        records: List<VaultRecord>
    ): PasswordAdminValidationError? {
        val result = PasswordNameRules.check(
            input = newName,
            existingNames = PasswordRecordNames.existingNames(records),
            ownName = targetName
        )
        return result.toAdminError()
    }

    fun targetNameError(
        targetName: String,
        records: List<VaultRecord>
    ): PasswordAdminValidationError? {
        val validation = PasswordNameRules.validate(targetName)
        if (validation is PasswordNameValidation.Invalid) {
            return validation.error.toAdminError(isTarget = true)
        }
        val canonical = (validation as PasswordNameValidation.Valid).canonical
        val matches = records.count { PasswordNameRules.canonicalKeyOrNull(it.name) == canonical }
        if (matches > 1) return PasswordAdminValidationError.AMBIGUOUS_TARGET_NAME
        return null
    }

    private fun PasswordNameValidation.toAdminError(): PasswordAdminValidationError? {
        return when (this) {
            is PasswordNameValidation.Valid -> null
            is PasswordNameValidation.Invalid -> error.toAdminError(isTarget = false)
        }
    }

    private fun PasswordNameError.toAdminError(isTarget: Boolean): PasswordAdminValidationError {
        return when (this) {
            PasswordNameError.RESERVED -> PasswordAdminValidationError.RESERVED_NAME
            PasswordNameError.DUPLICATE -> PasswordAdminValidationError.DUPLICATE_NAME
            PasswordNameError.EMPTY,
            PasswordNameError.TOO_LONG,
            PasswordNameError.INVALID_CHARACTER -> if (isTarget) {
                PasswordAdminValidationError.INVALID_TARGET_NAME
            } else {
                PasswordAdminValidationError.INVALID_NEW_NAME
            }
        }
    }
}

data class PasswordManagementFeedback(
    val opcode: Int,
    val message: String,
    val isError: Boolean,
    val status: PasswordAdminStatus? = null,
    val lockoutRemainingSeconds: Int = 0,
    val closeDialog: Boolean = false,
    val reloaded: Boolean = false
)

data class PasswordManagementUiState(
    val busy: Boolean = false,
    val activeOpcode: Int? = null,
    val requiresRefresh: Boolean = false,
    val feedback: PasswordManagementFeedback? = null
)

/**
 * Pure policy deciding which firmware statuses trigger a vault reload.
 * Only OK reloads on success, plus SETUP ALREADY_INITIALIZED which must
 * refresh rather than report setup success. Every error leaves the loaded
 * record list untouched.
 */
object PasswordManagementPolicy {
    fun requiresReload(opcode: Int, status: PasswordAdminStatus): Boolean {
        return status == PasswordAdminStatus.OK ||
            (opcode == PasswordAdminOpcodes.SETUP && status == PasswordAdminStatus.ALREADY_INITIALIZED)
    }

    fun successMessage(opcode: Int): String {
        return when (opcode) {
            PasswordAdminOpcodes.SETUP -> "Password vault initialized"
            PasswordAdminOpcodes.ADD -> "Password added"
            PasswordAdminOpcodes.UPDATE -> "Password updated"
            PasswordAdminOpcodes.DELETE -> "Password deleted"
            else -> "Success"
        }
    }
}

object PasswordManagementReducer {
    fun onStart(
        current: PasswordManagementUiState,
        opcode: Int
    ): PasswordManagementUiState {
        if (current.requiresRefresh) {
            return rejectRefreshRequired(current, opcode)
        }
        return current.copy(
            busy = true,
            activeOpcode = opcode,
            feedback = null
        )
    }

    fun rejectRefreshRequired(
        current: PasswordManagementUiState,
        opcode: Int
    ): PasswordManagementUiState {
        return onLocalRejection(
            current = current,
            opcode = opcode,
            message = PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE
        )
    }

    fun onValidationError(
        current: PasswordManagementUiState,
        opcode: Int,
        error: PasswordAdminValidationError
    ): PasswordManagementUiState {
        return current.copy(
            busy = false,
            activeOpcode = null,
            feedback = PasswordManagementFeedback(
                opcode = opcode,
                message = error.message,
                isError = true,
                closeDialog = false
            )
        )
    }

    fun onLocalRejection(
        current: PasswordManagementUiState,
        opcode: Int,
        message: String,
        status: PasswordAdminStatus? = null,
        lockoutRemainingSeconds: Int = 0
    ): PasswordManagementUiState {
        return current.copy(
            busy = false,
            activeOpcode = null,
            feedback = PasswordManagementFeedback(
                opcode = opcode,
                message = message,
                isError = true,
                status = status,
                lockoutRemainingSeconds = lockoutRemainingSeconds,
                closeDialog = false
            )
        )
    }

    fun onOutcome(
        current: PasswordManagementUiState,
        opcode: Int,
        outcome: PasswordAdminOutcome,
        reloadedOk: Boolean = true
    ): PasswordManagementUiState {
        val feedback: PasswordManagementFeedback
        val requiresRefresh: Boolean
        when (outcome) {
            is PasswordAdminOutcome.Completed -> {
                val result = outcome.result
                if (result.status == PasswordAdminStatus.OK) {
                    feedback = PasswordManagementFeedback(
                        opcode = opcode,
                        message = if (reloadedOk) {
                            PasswordManagementPolicy.successMessage(opcode)
                        } else {
                            "Operation completed, but refreshing the vault failed. Tap Refresh to reload."
                        },
                        isError = !reloadedOk,
                        status = result.status,
                        lockoutRemainingSeconds = result.lockoutRemainingSeconds,
                        closeDialog = true,
                        reloaded = reloadedOk
                    )
                    requiresRefresh = !reloadedOk
                } else if (opcode == PasswordAdminOpcodes.SETUP &&
                    result.status == PasswordAdminStatus.ALREADY_INITIALIZED
                ) {
                    feedback = PasswordManagementFeedback(
                        opcode = opcode,
                        message = if (reloadedOk) {
                            PasswordAdminMessages.describe(result.status)
                        } else {
                            "Password vault is already initialized, but refreshing it failed. Tap Refresh."
                        },
                        isError = !reloadedOk,
                        status = result.status,
                        closeDialog = true,
                        reloaded = reloadedOk
                    )
                    requiresRefresh = !reloadedOk
                } else {
                    feedback = PasswordManagementFeedback(
                        opcode = opcode,
                        message = PasswordAdminMessages.describe(
                            result.status,
                            result.lockoutRemainingSeconds
                        ),
                        isError = true,
                        status = result.status,
                        lockoutRemainingSeconds = result.lockoutRemainingSeconds,
                        closeDialog = false,
                        reloaded = false
                    )
                    requiresRefresh = current.requiresRefresh
                }
            }
            is PasswordAdminOutcome.Invalid -> {
                feedback = PasswordManagementFeedback(
                    opcode = opcode,
                    message = outcome.error.message,
                    isError = true,
                    closeDialog = false
                )
                requiresRefresh = current.requiresRefresh
            }
            is PasswordAdminOutcome.Unsupported -> {
                feedback = PasswordManagementFeedback(
                    opcode = opcode,
                    message = outcome.message,
                    isError = true,
                    closeDialog = false
                )
                requiresRefresh = current.requiresRefresh
            }
            is PasswordAdminOutcome.TransportError -> {
                feedback = PasswordManagementFeedback(
                    opcode = opcode,
                    message = outcome.message,
                    isError = true,
                    closeDialog = false
                )
                requiresRefresh = current.requiresRefresh || outcome.requiresRefresh
            }
            is PasswordAdminOutcome.Cancelled -> {
                feedback = PasswordManagementFeedback(
                    opcode = opcode,
                    message = outcome.message,
                    isError = true,
                    closeDialog = false
                )
                requiresRefresh = true
            }
        }
        return current.copy(
            busy = false,
            activeOpcode = null,
            requiresRefresh = requiresRefresh,
            feedback = feedback
        )
    }

    fun onRefreshCompleted(current: PasswordManagementUiState): PasswordManagementUiState {
        return current.copy(requiresRefresh = false)
    }

    fun onDisconnected(current: PasswordManagementUiState): PasswordManagementUiState {
        return current.copy(
            busy = false,
            activeOpcode = null,
            requiresRefresh = current.requiresRefresh || current.busy,
            feedback = null
        )
    }

    fun clearFeedback(current: PasswordManagementUiState): PasswordManagementUiState {
        return current.copy(feedback = null)
    }
}

/**
 * Pure vault-state transition for an admin outcome: only a reloadable success
 * (OK, or SETUP ALREADY_INITIALIZED) replaces the loaded snapshot; every other
 * status leaves the current list untouched.
 */
object PasswordManagementFlow {
    fun nextVaultState(
        current: PasswordsUiState,
        opcode: Int,
        outcome: PasswordAdminOutcome,
        reloadedState: PasswordsUiState
    ): PasswordsUiState {
        val shouldReload = outcome is PasswordAdminOutcome.Completed &&
            PasswordManagementPolicy.requiresReload(opcode, outcome.result.status)
        return if (shouldReload) reloadedState else current
    }
}

sealed interface PasswordAdminEntryDecision {
    data object Allowed : PasswordAdminEntryDecision
    data class Rejected(val state: PasswordManagementUiState) : PasswordAdminEntryDecision
}

/**
 * Entry guard shared by every ViewModel admin entry point (setup/add/update/
 * delete) and the launch path. A known-unknown/cancelled outcome requires a
 * successful Refresh before another non-idempotent E104 command may start.
 */
object PasswordAdminEntryGuard {
    fun rejectForState(
        current: PasswordManagementUiState,
        opcode: Int
    ): PasswordManagementUiState? {
        if (current.requiresRefresh) {
            return PasswordManagementReducer.rejectRefreshRequired(current, opcode)
        }
        if (current.busy) {
            return PasswordManagementReducer.onLocalRejection(
                current = current,
                opcode = opcode,
                message = PasswordAdminMessages.describe(PasswordAdminStatus.BUSY, 0),
                status = PasswordAdminStatus.BUSY
            )
        }
        return null
    }

    fun evaluate(
        current: PasswordManagementUiState,
        opcode: Int,
        connected: Boolean,
        adminSupported: () -> Boolean
    ): PasswordAdminEntryDecision {
        rejectForState(current, opcode)?.let {
            return PasswordAdminEntryDecision.Rejected(it)
        }
        if (!connected) {
            return PasswordAdminEntryDecision.Rejected(
                PasswordManagementReducer.onLocalRejection(
                    current = current,
                    opcode = opcode,
                    message = "Keyboard is not connected"
                )
            )
        }
        if (!adminSupported()) {
            return PasswordAdminEntryDecision.Rejected(
                PasswordManagementReducer.onLocalRejection(
                    current = current,
                    opcode = opcode,
                    message = "Firmware does not support password vault management"
                )
            )
        }
        return PasswordAdminEntryDecision.Allowed
    }
}

/** Action gating shared by the Passwords tab UI and tests. */
object PasswordManagementGating {
    fun canManage(
        vaultState: PasswordsUiState,
        management: PasswordManagementUiState,
        adminSupported: Boolean
    ): Boolean {
        return adminSupported &&
            !management.busy &&
            !management.requiresRefresh &&
            (vaultState is PasswordsUiState.Empty || vaultState is PasswordsUiState.Records)
    }

    fun canSetup(
        vaultState: PasswordsUiState,
        management: PasswordManagementUiState,
        adminSupported: Boolean
    ): Boolean {
        return adminSupported &&
            !management.busy &&
            !management.requiresRefresh &&
            vaultState is PasswordsUiState.Uninitialized
    }

    fun canRefresh(
        vaultState: PasswordsUiState,
        management: PasswordManagementUiState
    ): Boolean {
        return PasswordVaultStateReducer.canRefresh(vaultState) && !management.busy
    }

    fun canExport(
        vaultState: PasswordsUiState,
        management: PasswordManagementUiState,
        isExporting: Boolean
    ): Boolean {
        return PasswordVaultStateReducer.canExport(vaultState) &&
            !isExporting &&
            !management.busy &&
            !management.requiresRefresh
    }
}
