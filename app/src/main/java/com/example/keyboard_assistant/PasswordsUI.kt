// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

private sealed interface PasswordDialog {
    object Setup : PasswordDialog
    object Add : PasswordDialog
    data class Edit(val info: PasswordRecordInfo) : PasswordDialog
    data class Delete(val info: PasswordRecordInfo) : PasswordDialog
    data class Details(val info: PasswordRecordInfo) : PasswordDialog
}

private const val NAME_HELPER =
    "1–15 printable ASCII characters; leading/trailing spaces trimmed; internal spaces allowed"
private const val SECRET_HELPER =
    "8–64 printable ASCII characters, no spaces"
private const val LOCAL_PASSWORD_HELPER =
    "Local vault password (8–64 printable ASCII characters, no spaces)"

/**
 * Passwords tab: encrypted vault list/details and backup export, plus
 * name-keyed management (setup/add/edit/delete) over E104/E105 when the
 * keyboard firmware exposes it. Never decrypts records, never fetches or shows
 * stored plaintext passwords, and never emits an input/typing command.
 */
@Composable
fun PasswordsScreen(
    state: PasswordsUiState,
    isExporting: Boolean,
    adminSupported: Boolean,
    managementState: PasswordManagementUiState,
    onRefresh: () -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    pendingBackupImport: PendingBackupImport?,
    onConfirmBackupImport: () -> Unit,
    onCancelBackupImport: () -> Unit,
    onClearManagementFeedback: () -> Unit,
    onSetupVault: (localPassword: String) -> Unit,
    onAddPassword: (
        newName: String,
        generate: Boolean,
        charsetMask: Int,
        genLen: Int,
        manualSecret: String,
        localPassword: String
    ) -> Unit,
    onUpdatePassword: (
        targetName: String,
        rename: Boolean,
        newName: String,
        replacePassword: Boolean,
        generate: Boolean,
        charsetMask: Int,
        genLen: Int,
        manualSecret: String,
        localPassword: String
    ) -> Unit,
    onDeletePassword: (targetName: String, localPassword: String) -> Unit,
    localBackupStatus: LocalBackupStatus,
    vaultSyncState: PasswordVaultSyncSnapshot,
    onUseKeyboardVersion: () -> Unit,
    onConfirmLegacyMigration: () -> Unit,
    onCancelLegacyMigration: () -> Unit,
    onRestoreKeyboardFromLocal: () -> Unit,
    pendingRestoreConfirmation: RestoreKeyboardConfirmation?,
    onConfirmRestoreKeyboardFromLocal: () -> Unit,
    onCancelRestoreKeyboardFromLocal: () -> Unit,
    modifier: Modifier = Modifier
) {
    val records = (state as? PasswordsUiState.Records)?.records ?: emptyList()
    val recordInfos = PasswordRecordNames.analyze(records)
    val existingNames = PasswordRecordNames.existingNames(records)

    var dialog by remember { mutableStateOf<PasswordDialog?>(null) }

    val syncUnavailable = vaultSyncState.busy || vaultSyncState.loading
    val canManage = PasswordManagementGating.canManage(state, managementState, adminSupported) &&
        !syncUnavailable
    val canSetup = PasswordManagementGating.canSetup(state, managementState, adminSupported) &&
        !syncUnavailable
    val canRefresh = PasswordManagementGating.canRefresh(state, managementState) &&
        !syncUnavailable
    val exportGate = PasswordVaultExportGate.evaluate(
        ExportGateInput(
            cache = vaultSyncState.cache,
            firmwareUnsupported = vaultSyncState.firmwareUnsupported,
            busy = managementState.busy || syncUnavailable,
            exporting = isExporting || vaultSyncState.exporting
        )
    )
    val canExport = exportGate.allowed
    val canImportBackup = vaultSyncState.importGate.allowed &&
        !managementState.busy &&
        !managementState.requiresRefresh &&
        !isExporting &&
        !vaultSyncState.exporting &&
        !vaultSyncState.busy &&
        !vaultSyncState.loading &&
        pendingBackupImport == null

    LaunchedEffect(state) {
        if (state is PasswordsUiState.Disconnected ||
            state is PasswordsUiState.Unsupported ||
            state is PasswordsUiState.Loading
        ) {
            dialog = null
        }
    }

    LaunchedEffect(managementState.feedback) {
        val feedback = managementState.feedback
        if (feedback != null && feedback.closeDialog) {
            dialog = null
        }
    }

    fun openDialog(next: PasswordDialog) {
        onClearManagementFeedback()
        dialog = next
    }

    val closeDialog = {
        onClearManagementFeedback()
        dialog = null
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text(
            text = "Password Vault",
            style = MaterialTheme.typography.headlineSmall
        )
        Spacer(modifier = Modifier.height(8.dp))

        PasswordVaultStatusCard(
            state = state,
            adminSupported = adminSupported,
            managementState = managementState,
            canSetup = canSetup,
            onSetupClick = { openDialog(PasswordDialog.Setup) }
        )
        Spacer(modifier = Modifier.height(8.dp))

        VaultSyncStatusArea(
            snapshot = vaultSyncState,
            managementRequiresRefresh = managementState.requiresRefresh,
            onUseKeyboardVersion = onUseKeyboardVersion,
            onConfirmLegacyMigration = onConfirmLegacyMigration,
            onCancelLegacyMigration = onCancelLegacyMigration,
            onRestoreKeyboardFromLocal = onRestoreKeyboardFromLocal
        )
        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = "Records are keyed by their plaintext name. The App never decrypts records " +
                "or shows stored passwords, and there is no input/typing control; passwords " +
                "remain encrypted on the keyboard.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))

        if (managementState.requiresRefresh) {
            Text(
                text = "The last operation outcome is unknown. Tap Refresh to reload the vault " +
                    "before trying another change.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(8.dp))
        }

        if (!adminSupported &&
            (state is PasswordsUiState.Uninitialized ||
                state is PasswordsUiState.Empty ||
                state is PasswordsUiState.Records)
        ) {
            Text(
                text = "This firmware exposes encrypted backup only. Vault management " +
                    "(setup/add/edit/delete) is not supported; listing still works. Explicit v3 " +
                    "export requires kind-3 revision support and a local cache.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { openDialog(PasswordDialog.Add) },
                enabled = canManage,
                modifier = Modifier.weight(1f)
            ) {
                Text("Add Password")
            }
            OutlinedButton(
                onClick = onRefresh,
                enabled = canRefresh,
                modifier = Modifier.weight(1f)
            ) {
                Text("Refresh")
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = onExportBackup,
            enabled = canExport,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (isExporting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
            } else {
                Text("Export Backup")
            }
        }
        if (!exportGate.allowed &&
            exportGate.reason != ExportGateReason.BUSY &&
            exportGate.reason != ExportGateReason.EXPORTING
        ) {
            Text(
                text = PasswordVaultExportGate.unavailableMessage(exportGate.reason),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        OutlinedButton(
            onClick = onImportBackup,
            enabled = canImportBackup,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Import backup (从 JSON 导入)")
        }
        if (!canImportBackup) {
            if (managementState.requiresRefresh) {
                Text(
                    text = PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Text(
                text = IMPORT_REQUIRES_SYNC_MESSAGE,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(6.dp))

        if (vaultSyncState.decision == PasswordVaultSyncDecision.UnsupportedFirmware) {
            val localBackupText = LocalBackupStatusFormatter.format(localBackupStatus)
            Text(
                text = localBackupText.message,
                style = MaterialTheme.typography.bodySmall,
                color = if (localBackupText.isError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            localBackupText.lastSavedMessage?.let { lastSaved ->
                Text(
                    text = lastSaved,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Text(
            text = "Local cache entries stay in app-private storage per keyboard address; " +
                "clearing App data or uninstalling removes them. Exported files remain user-managed.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        val pageFeedback = managementState.feedback
        if (pageFeedback != null && dialog == null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = pageFeedback.message,
                style = MaterialTheme.typography.bodySmall,
                color = if (pageFeedback.isError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                }
            )
        }

        val duplicateCount = recordInfos.count { it.duplicateName }
        if (duplicateCount > 0) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Duplicate record names detected. Duplicate rows cannot be edited or " +
                    "deleted until resolved.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (recordInfos.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(recordInfos) { _, info ->
                        PasswordRecordCard(
                            info = info,
                            canEditDelete = canManage && info.manageable,
                            onViewDetails = { openDialog(PasswordDialog.Details(info)) },
                            onEdit = { openDialog(PasswordDialog.Edit(info)) },
                            onDelete = { openDialog(PasswordDialog.Delete(info)) }
                        )
                    }
                }
            }
        }
    }

    when (val current = dialog) {
        null -> Unit
        PasswordDialog.Setup -> SetupVaultDialog(
            busy = managementState.busy,
            requiresRefresh = managementState.requiresRefresh,
            feedback = managementState.feedback,
            onDismiss = closeDialog,
            onSubmit = { localPassword -> onSetupVault(localPassword) }
        )
        PasswordDialog.Add -> AddPasswordDialog(
            existingNames = existingNames,
            busy = managementState.busy,
            requiresRefresh = managementState.requiresRefresh,
            feedback = managementState.feedback,
            onDismiss = closeDialog,
            onSubmit = { name, generate, mask, genLen, manualSecret, localPassword ->
                onAddPassword(name, generate, mask, genLen, manualSecret, localPassword)
            }
        )
        is PasswordDialog.Edit -> EditPasswordDialog(
            info = current.info,
            existingNames = existingNames,
            busy = managementState.busy,
            requiresRefresh = managementState.requiresRefresh,
            feedback = managementState.feedback,
            onDismiss = closeDialog,
            onSubmit = { target, rename, newName, replace, generate, mask, genLen, manualSecret, local ->
                onUpdatePassword(
                    target, rename, newName, replace, generate, mask, genLen, manualSecret, local
                )
            }
        )
        is PasswordDialog.Delete -> DeletePasswordDialog(
            info = current.info,
            busy = managementState.busy,
            requiresRefresh = managementState.requiresRefresh,
            feedback = managementState.feedback,
            onDismiss = closeDialog,
            onSubmit = { target, localPassword -> onDeletePassword(target, localPassword) }
        )
        is PasswordDialog.Details -> RecordDetailsDialog(
            info = current.info,
            canManage = canManage && current.info.manageable,
            onDismiss = closeDialog,
            onEdit = { openDialog(PasswordDialog.Edit(current.info)) },
            onDelete = { openDialog(PasswordDialog.Delete(current.info)) }
        )
    }

    pendingBackupImport?.let { pending ->
        BackupImportPreviewDialog(
            pending = pending,
            onConfirm = onConfirmBackupImport,
            onCancel = onCancelBackupImport
        )
    }

    pendingRestoreConfirmation?.let { confirmation ->
        RestoreKeyboardConfirmationDialog(
            confirmation = confirmation,
            onConfirm = onConfirmRestoreKeyboardFromLocal,
            onCancel = onCancelRestoreKeyboardFromLocal
        )
    }
}

@Composable
private fun BackupImportPreviewDialog(
    pending: PendingBackupImport,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    val preview = pending.preview
    PasswordDialogShell(
        title = "Import Backup Preview",
        busy = false,
        onDismiss = onCancel
    ) {
        DetailRow("Record count", preview.recordCount.toString())
        DetailRow("Exported at", preview.exportedAt)
        DetailRow(
            "JSON source revision",
            PasswordImportFlow.sourceRevisionText(preview)
        )
        DetailRow("Device name", preview.deviceName)
        DetailRow("Schema version", "v${preview.schemaVersion}")
        if (preview.warnings.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            preview.warnings.forEach { warning ->
                Text(
                    text = warning,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "The backup contains encrypted records only. No plaintext passwords are " +
                "shown, and the JSON source revision is never used as the local revision.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = IMPORT_OVERWRITE_CONFIRMATION_MESSAGE,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.error
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = onCancel,
                modifier = Modifier.weight(1f)
            ) {
                Text("取消")
            }
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error
                ),
                modifier = Modifier.weight(1f)
            ) {
                Text("确认")
            }
        }
    }
}

@Composable
private fun RestoreKeyboardConfirmationDialog(
    confirmation: RestoreKeyboardConfirmation,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    PasswordDialogShell(
        title = "Restore Keyboard from Local Cache",
        busy = false,
        onDismiss = onCancel
    ) {
        Text(
            text = confirmation.warningText(),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
        )
        Spacer(modifier = Modifier.height(8.dp))
        DetailRow("Device", confirmation.deviceName)
        DetailRow(
            "Keyboard revision",
            confirmation.keyboardRevision?.toString() ?: "none (no vault)"
        )
        DetailRow("Local backup revision", confirmation.localRevision.toString())
        DetailRow("Records", confirmation.entry.records.size.toString())
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "The keyboard vault is replaced only after explicit confirmation. " +
                "Cancel leaves the local cache and keyboard untouched.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = onCancel,
                modifier = Modifier.weight(1f)
            ) {
                Text("取消")
            }
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error
                ),
                modifier = Modifier.weight(1f)
            ) {
                Text("确认")
            }
        }
    }
}

@Composable
private fun VaultSyncStatusArea(
    snapshot: PasswordVaultSyncSnapshot,
    managementRequiresRefresh: Boolean,
    onUseKeyboardVersion: () -> Unit,
    onConfirmLegacyMigration: () -> Unit,
    onCancelLegacyMigration: () -> Unit,
    onRestoreKeyboardFromLocal: () -> Unit
) {
    val ui = PasswordVaultSyncStatusFormatter.format(snapshot)
    val actionsEnabled = !snapshot.busy && !snapshot.loading
    val detailColor = if (ui.isError) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = ui.title,
                style = MaterialTheme.typography.titleSmall,
                color = if (ui.isError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
            ui.detail?.let { detail ->
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = detailColor
                )
            }
            if (ui.showUseKeyboardVersion) {
                OutlinedButton(
                    onClick = onUseKeyboardVersion,
                    enabled = actionsEnabled,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Use keyboard version")
                }
            }
            if (ui.showRestoreFromLocal) {
                val restoreEnabled = ui.restoreEnabled &&
                    actionsEnabled &&
                    !managementRequiresRefresh
                OutlinedButton(
                    onClick = onRestoreKeyboardFromLocal,
                    enabled = restoreEnabled,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Restore keyboard from local cache")
                }
                val explanation = if (managementRequiresRefresh) {
                    PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE
                } else {
                    ui.restoreExplanation
                }
                explanation?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (managementRequiresRefresh) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
            if (ui.showConfirmLegacyMigration || ui.showCancelLegacyMigration) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (ui.showConfirmLegacyMigration) {
                        Button(
                            onClick = onConfirmLegacyMigration,
                            enabled = actionsEnabled,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Confirm migration")
                        }
                    }
                    if (ui.showCancelLegacyMigration) {
                        OutlinedButton(
                            onClick = onCancelLegacyMigration,
                            enabled = actionsEnabled,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Cancel")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PasswordVaultStatusCard(
    state: PasswordsUiState,
    adminSupported: Boolean,
    managementState: PasswordManagementUiState,
    canSetup: Boolean,
    onSetupClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            when (state) {
                is PasswordsUiState.Disconnected -> {
                    Text(
                        text = state.statusText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Connect to a keyboard from the Keyboard tab to read or manage the encrypted vault.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                PasswordsUiState.Idle -> {
                    Text(
                        text = "Connected",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Tap Refresh to read the encrypted vault.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                PasswordsUiState.Loading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = "Reading encrypted vault...",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }
                PasswordsUiState.Unsupported -> {
                    Text(
                        text = "Firmware does not support password backup",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "The keyboard does not expose the password backup characteristics. " +
                            "Keyboard and macro features are unaffected.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                PasswordsUiState.Uninitialized -> {
                    Text(
                        text = "Vault not initialized",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (adminSupported) {
                            "No password vault was found on the keyboard. Set up a local password to create one."
                        } else {
                            "No password vault was found on the keyboard, and this firmware does not support vault setup."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (adminSupported) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = onSetupClick,
                            enabled = canSetup
                        ) {
                            Text("Set Up Vault")
                        }
                    }
                }
                is PasswordsUiState.Empty -> {
                    Text(
                        text = "Vault initialized — 0 records",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "The vault metadata is valid and no password records are stored yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is PasswordsUiState.Records -> {
                    val countText = "${state.records.size} record${if (state.records.size == 1) "" else "s"}"
                    Text(
                        text = if (state.corruptNames.isNotEmpty()) {
                            "$countText loaded · ${state.corruptNames.size} corrupt/unsupported skipped"
                        } else {
                            "$countText loaded"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium
                    )
                }
                is PasswordsUiState.Error -> {
                    Text(
                        text = "Vault read error",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = state.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (managementState.busy) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Sending password command to keyboard...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun PasswordRecordCard(
    info: PasswordRecordInfo,
    canEditDelete: Boolean,
    onViewDetails: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = info.displayTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Encrypted record: ${info.record.rawRecord.size} B",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (info.unmanageableReason != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = info.unmanageableReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TextButton(onClick = onViewDetails) {
                    Text("View details")
                }
                TextButton(onClick = onEdit, enabled = canEditDelete) {
                    Text("Edit")
                }
                TextButton(onClick = onDelete, enabled = canEditDelete) {
                    Text("Delete")
                }
            }
        }
    }
}

@Composable
private fun PasswordDialogShell(
    title: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.height(12.dp))
                content()
            }
        }
    }
}

@Composable
private fun DialogFeedback(
    busy: Boolean,
    feedback: PasswordManagementFeedback?,
    opcode: Int,
    localError: String?
) {
    if (busy) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            Text("Sending to keyboard...", style = MaterialTheme.typography.bodySmall)
        }
        Spacer(modifier = Modifier.height(8.dp))
        return
    }
    val message = localError
        ?: feedback?.takeIf { it.opcode == opcode && !it.closeDialog }?.message
    if (message != null) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun SecretTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
private fun ModeSelector(
    generate: Boolean,
    onGenerateChange: (Boolean) -> Unit,
    enabled: Boolean
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RadioButton(
            selected = generate,
            onClick = { onGenerateChange(true) },
            enabled = enabled
        )
        Text("Generate")
        Spacer(modifier = Modifier.width(16.dp))
        RadioButton(
            selected = !generate,
            onClick = { onGenerateChange(false) },
            enabled = enabled
        )
        Text("Manual")
    }
}

@Composable
private fun CharsetCheckboxes(
    charsetMask: Int,
    charsetError: String?,
    enabled: Boolean,
    onMaskChange: (Int) -> Unit,
    onCharsetError: (String?) -> Unit
) {
    Column {
        Text(
            text = "Character sets",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        for ((bit, label) in PasswordCharsetBits.OPTIONS) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Checkbox(
                    checked = (charsetMask and bit) != 0,
                    enabled = enabled,
                    onCheckedChange = { checked ->
                        val result = PasswordCharsetSelection.toggle(charsetMask, bit, checked)
                        onMaskChange(result.mask)
                        onCharsetError(
                            if (result.rejectedLast) PasswordCharsetSelection.LAST_SET_MESSAGE else null
                        )
                    }
                )
                Text(label)
            }
        }
        if (charsetError != null) {
            Text(
                text = charsetError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun SetupVaultDialog(
    busy: Boolean,
    requiresRefresh: Boolean,
    feedback: PasswordManagementFeedback?,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var localPassword by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }
    val enabled = !busy && !requiresRefresh

    fun clearSecrets() {
        localPassword = ""
        confirmPassword = ""
    }

    PasswordDialogShell(
        title = "Set Up Password Vault",
        busy = busy,
        onDismiss = {
            clearSecrets()
            localError = null
            onDismiss()
        }
    ) {
        Text(
            text = "Choose the local vault password used to authorize password management on the keyboard. " +
                "It is sent once over the encrypted link and never stored by the App.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        SecretTextField(
            value = localPassword,
            onValueChange = { localPassword = it; localError = null },
            label = "Local password",
            enabled = enabled
        )
        Spacer(modifier = Modifier.height(8.dp))
        SecretTextField(
            value = confirmPassword,
            onValueChange = { confirmPassword = it; localError = null },
            label = "Confirm local password",
            enabled = enabled
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = LOCAL_PASSWORD_HELPER,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        DialogFeedback(busy, feedback, PasswordAdminOpcodes.SETUP, localError)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = {
                    clearSecrets()
                    localError = null
                    onDismiss()
                },
                enabled = !busy,
                modifier = Modifier.weight(1f)
            ) {
                Text("Cancel")
            }
            Button(
                onClick = {
                    val local = localPassword
                    val error = when {
                        local != confirmPassword -> "Local passwords do not match"
                        PasswordSecretRules.validate(local) != null ->
                            "Local password must be 8–64 printable ASCII characters without spaces"
                        else -> null
                    }
                    localError = error
                    if (error == null) {
                        onSubmit(local)
                        clearSecrets()
                    }
                },
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Set Up Vault")
            }
        }
    }
}

@Composable
private fun AddPasswordDialog(
    existingNames: List<String>,
    busy: Boolean,
    requiresRefresh: Boolean,
    feedback: PasswordManagementFeedback?,
    onDismiss: () -> Unit,
    onSubmit: (
        name: String,
        generate: Boolean,
        charsetMask: Int,
        genLen: Int,
        manualSecret: String,
        localPassword: String
    ) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var generate by remember { mutableStateOf(true) }
    var charsetMask by remember { mutableStateOf(PasswordCharsetBits.ALL) }
    var charsetError by remember { mutableStateOf<String?>(null) }
    var genLenText by remember {
        mutableStateOf(PasswordGenerationRules.DEFAULT_LENGTH.toString())
    }
    var manualSecret by remember { mutableStateOf("") }
    var localPassword by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }
    val enabled = !busy && !requiresRefresh

    fun clearSecrets() {
        manualSecret = ""
        localPassword = ""
    }

    PasswordDialogShell(
        title = "Add Password",
        busy = busy,
        onDismiss = {
            clearSecrets()
            localError = null
            onDismiss()
        }
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it; localError = null },
            label = { Text("Record name") },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = NAME_HELPER,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        ModeSelector(
            generate = generate,
            onGenerateChange = { generate = it; localError = null },
            enabled = enabled
        )
        if (generate) {
            OutlinedTextField(
                value = genLenText,
                onValueChange = { text ->
                    genLenText = text.filter { it.isDigit() }.take(3)
                    localError = null
                },
                label = { Text("Generated length (8–64)") },
                singleLine = true,
                enabled = enabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            CharsetCheckboxes(
                charsetMask = charsetMask,
                charsetError = charsetError,
                enabled = enabled,
                onMaskChange = { charsetMask = it; localError = null },
                onCharsetError = { charsetError = it }
            )
        } else {
            SecretTextField(
                value = manualSecret,
                onValueChange = { manualSecret = it; localError = null },
                label = "Password",
                enabled = enabled
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = SECRET_HELPER,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        SecretTextField(
            value = localPassword,
            onValueChange = { localPassword = it; localError = null },
            label = "Local password",
            enabled = enabled
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Required to authorize changes to an initialized vault.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        DialogFeedback(busy, feedback, PasswordAdminOpcodes.ADD, localError)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = {
                    clearSecrets()
                    localError = null
                    onDismiss()
                },
                enabled = !busy,
                modifier = Modifier.weight(1f)
            ) {
                Text("Cancel")
            }
            Button(
                onClick = {
                    val nameCheck = PasswordNameRules.check(name, existingNames)
                    if (nameCheck is PasswordNameValidation.Invalid) {
                        localError = nameCheck.error.message
                        return@Button
                    }
                    if (generate) {
                        if (charsetMask !in 1..PasswordCharsetBits.ALL) {
                            localError = PasswordCharsetSelection.LAST_SET_MESSAGE
                            return@Button
                        }
                        val len = genLenText.toIntOrNull()
                        if (len == null || !PasswordGenerationRules.isValidLength(len)) {
                            localError = "Generated password length must be 8–64"
                            return@Button
                        }
                    } else if (PasswordSecretRules.validate(manualSecret) != null) {
                        localError = "Password must be 8–64 printable ASCII characters without spaces"
                        return@Button
                    }
                    if (PasswordSecretRules.validate(localPassword) != null) {
                        localError = "Local password must be 8–64 printable ASCII characters without spaces"
                        return@Button
                    }
                    localError = null
                    charsetError = null
                    if (generate) {
                        val len = genLenText.toInt()
                        val mask = charsetMask
                        val local = localPassword
                        manualSecret = ""
                        localPassword = ""
                        onSubmit(name, true, mask, len, "", local)
                    } else {
                        val secret = manualSecret
                        val local = localPassword
                        manualSecret = ""
                        localPassword = ""
                        onSubmit(name, false, 0, 0, secret, local)
                    }
                },
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Add Password")
            }
        }
    }
}

@Composable
private fun EditPasswordDialog(
    info: PasswordRecordInfo,
    existingNames: List<String>,
    busy: Boolean,
    requiresRefresh: Boolean,
    feedback: PasswordManagementFeedback?,
    onDismiss: () -> Unit,
    onSubmit: (
        targetName: String,
        rename: Boolean,
        newName: String,
        replacePassword: Boolean,
        generate: Boolean,
        charsetMask: Int,
        genLen: Int,
        manualSecret: String,
        localPassword: String
    ) -> Unit
) {
    val currentName = info.displayName
    var rename by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf(currentName) }
    var replacePassword by remember { mutableStateOf(false) }
    var generate by remember { mutableStateOf(true) }
    var charsetMask by remember { mutableStateOf(PasswordCharsetBits.ALL) }
    var charsetError by remember { mutableStateOf<String?>(null) }
    var genLenText by remember {
        mutableStateOf(PasswordGenerationRules.DEFAULT_LENGTH.toString())
    }
    var manualSecret by remember { mutableStateOf("") }
    var localPassword by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }
    val enabled = !busy && !requiresRefresh

    fun clearSecrets() {
        manualSecret = ""
        localPassword = ""
    }

    PasswordDialogShell(
        title = "Edit Password",
        busy = busy,
        onDismiss = {
            clearSecrets()
            localError = null
            onDismiss()
        }
    ) {
        Text(
            text = "Current name: $currentName",
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Existing passwords cannot be viewed. Rename the record and/or replace its password.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = rename,
                enabled = enabled,
                onCheckedChange = { rename = it; localError = null }
            )
            Text("Rename record")
        }
        if (rename) {
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it; localError = null },
                label = { Text("New record name") },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = NAME_HELPER,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(8.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = replacePassword,
                enabled = enabled,
                onCheckedChange = { replacePassword = it; localError = null }
            )
            Text("Replace password")
        }
        if (replacePassword) {
            ModeSelector(
                generate = generate,
                onGenerateChange = { generate = it; localError = null },
                enabled = enabled
            )
            if (generate) {
                OutlinedTextField(
                    value = genLenText,
                    onValueChange = { text ->
                        genLenText = text.filter { it.isDigit() }.take(3)
                        localError = null
                    },
                    label = { Text("Generated length (8–64)") },
                    singleLine = true,
                    enabled = enabled,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                CharsetCheckboxes(
                    charsetMask = charsetMask,
                    charsetError = charsetError,
                    enabled = enabled,
                    onMaskChange = { charsetMask = it; localError = null },
                    onCharsetError = { charsetError = it }
                )
            } else {
                SecretTextField(
                    value = manualSecret,
                    onValueChange = { manualSecret = it; localError = null },
                    label = "New password",
                    enabled = enabled
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = SECRET_HELPER,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))

        SecretTextField(
            value = localPassword,
            onValueChange = { localPassword = it; localError = null },
            label = "Local password",
            enabled = enabled
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Required to authorize changes to the vault.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        DialogFeedback(busy, feedback, PasswordAdminOpcodes.UPDATE, localError)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = {
                    clearSecrets()
                    localError = null
                    onDismiss()
                },
                enabled = !busy,
                modifier = Modifier.weight(1f)
            ) {
                Text("Cancel")
            }
            Button(
                onClick = {
                    if (!rename && !replacePassword) {
                        localError = "Choose to rename the record or replace its password"
                        return@Button
                    }
                    if (rename) {
                        val nameCheck = PasswordNameRules.check(
                            newName,
                            existingNames,
                            ownName = currentName
                        )
                        if (nameCheck is PasswordNameValidation.Invalid) {
                            localError = nameCheck.error.message
                            return@Button
                        }
                    }
                    var len = 0
                    var mask = 0
                    if (replacePassword) {
                        if (generate) {
                            if (charsetMask !in 1..PasswordCharsetBits.ALL) {
                                localError = PasswordCharsetSelection.LAST_SET_MESSAGE
                                return@Button
                            }
                            val parsed = genLenText.toIntOrNull()
                            if (parsed == null || !PasswordGenerationRules.isValidLength(parsed)) {
                                localError = "Generated password length must be 8–64"
                                return@Button
                            }
                            len = parsed
                            mask = charsetMask
                        } else if (PasswordSecretRules.validate(manualSecret) != null) {
                            localError = "Password must be 8–64 printable ASCII characters without spaces"
                            return@Button
                        }
                    }
                    if (PasswordSecretRules.validate(localPassword) != null) {
                        localError = "Local password must be 8–64 printable ASCII characters without spaces"
                        return@Button
                    }
                    localError = null
                    charsetError = null
                    val target = currentName
                    val renameFlag = rename
                    val renameValue = if (rename) newName else ""
                    val replaceFlag = replacePassword
                    val generateFlag = replacePassword && generate
                    val maskValue = if (generateFlag) mask else 0
                    val lenValue = if (generateFlag) len else 0
                    val secretValue = if (replacePassword && !generate) manualSecret else ""
                    val local = localPassword
                    clearSecrets()
                    onSubmit(
                        target, renameFlag, renameValue, replaceFlag,
                        generateFlag, maskValue, lenValue, secretValue, local
                    )
                },
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Save Changes")
            }
        }
    }
}

@Composable
private fun DeletePasswordDialog(
    info: PasswordRecordInfo,
    busy: Boolean,
    requiresRefresh: Boolean,
    feedback: PasswordManagementFeedback?,
    onDismiss: () -> Unit,
    onSubmit: (targetName: String, localPassword: String) -> Unit
) {
    val targetName = info.displayName
    var localPassword by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }
    val enabled = !busy && !requiresRefresh

    fun clearSecrets() {
        localPassword = ""
    }

    PasswordDialogShell(
        title = "Delete Password",
        busy = busy,
        onDismiss = {
            clearSecrets()
            localError = null
            onDismiss()
        }
    ) {
        Text(
            text = "Delete record \"$targetName\" from the keyboard vault? This cannot be undone.",
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(modifier = Modifier.height(8.dp))
        SecretTextField(
            value = localPassword,
            onValueChange = { localPassword = it; localError = null },
            label = "Local password",
            enabled = enabled
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Required to authorize deletion.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        DialogFeedback(busy, feedback, PasswordAdminOpcodes.DELETE, localError)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = {
                    clearSecrets()
                    localError = null
                    onDismiss()
                },
                enabled = !busy,
                modifier = Modifier.weight(1f)
            ) {
                Text("Cancel")
            }
            Button(
                onClick = {
                    if (PasswordSecretRules.validate(localPassword) != null) {
                        localError = "Local password must be 8–64 printable ASCII characters without spaces"
                        return@Button
                    }
                    localError = null
                    val local = localPassword
                    clearSecrets()
                    onSubmit(targetName, local)
                },
                enabled = enabled,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error
                ),
                modifier = Modifier.weight(1f)
            ) {
                Text("Delete")
            }
        }
    }
}

@Composable
private fun RecordDetailsDialog(
    info: PasswordRecordInfo,
    canManage: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    PasswordDialogShell(
        title = "Record Details",
        busy = false,
        onDismiss = onDismiss
    ) {
        Text(
            text = info.displayTitle,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium
        )
        Spacer(modifier = Modifier.height(8.dp))
        DetailRow("Name", info.displayTitle)
        DetailRow("Name length", "${info.displayName.toByteArray(Charsets.UTF_8).size} B")
        DetailRow("Record format", "v${PasswordVaultLimits.RECORD_FORMAT_VERSION} encrypted")
        DetailRow("Encrypted record size", "${info.record.rawRecord.size} B")
        DetailRow("Ciphertext size", "${info.record.ciphertext.size} B")
        DetailRow("Nonce size", "${info.record.nonce.size} B")
        DetailRow("Auth tag size", "${info.record.tag.size} B")
        if (info.unmanageableReason != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = info.unmanageableReason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Encrypted contents are opaque to the App. No password is decrypted, fetched or displayed.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (canManage) {
                OutlinedButton(
                    onClick = onEdit,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Edit")
                }
                OutlinedButton(
                    onClick = onDelete,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Delete")
                }
            }
            Button(
                onClick = onDismiss,
                modifier = Modifier.weight(1f)
            ) {
                Text("Close")
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
    }
}
