// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Read-only Passwords tab: shows the encrypted vault status and the metadata
 * names/sizes of valid records, and exports the encrypted vault backup.
 * It never displays plaintext passwords and has no decrypt/edit/restore controls.
 */
@Composable
fun PasswordsScreen(
    state: PasswordsUiState,
    isExporting: Boolean,
    onRefresh: () -> Unit,
    onExportBackup: () -> Unit,
    modifier: Modifier = Modifier
) {
    val canRefresh = PasswordVaultStateReducer.canRefresh(state)
    val canExport = PasswordVaultStateReducer.canExport(state) && !isExporting
    val records = (state as? PasswordsUiState.Records)?.records ?: emptyList()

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

        PasswordVaultStatusCard(state)
        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = "Backups contain encrypted password records and plaintext record names. " +
                "They do not include your local password or plaintext passwords, and can only " +
                "be used with backup-aware keyboard firmware.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onRefresh,
                enabled = canRefresh,
                modifier = Modifier.weight(1f)
            ) {
                Text("Refresh")
            }
            Button(
                onClick = onExportBackup,
                enabled = canExport,
                modifier = Modifier.weight(1f)
            ) {
                if (isExporting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Text("Export backup")
                }
            }
        }
        Spacer(modifier = Modifier.height(12.dp))

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (records.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(records, key = { it.id }) { record ->
                        PasswordRecordCard(record)
                    }
                }
            }
        }
    }
}

@Composable
private fun PasswordVaultStatusCard(state: PasswordsUiState) {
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
                        text = "Connect to a keyboard from the Keyboard tab to read the encrypted vault.",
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
                        text = "No password vault was found on the keyboard.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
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
                        text = if (state.corruptCount > 0) {
                            "$countText loaded · ${state.corruptCount} corrupt/unsupported skipped"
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
        }
    }
}

@Composable
private fun PasswordRecordCard(record: VaultRecord) {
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
                    text = "ID ${record.id.toString().padStart(2, '0')}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "Encrypted record: ${record.rawRecord.size} B",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = record.name,
                style = MaterialTheme.typography.bodyLarge
            )
        }
    }
}
