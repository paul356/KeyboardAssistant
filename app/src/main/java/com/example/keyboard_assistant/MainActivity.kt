// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.keyboard_assistant.ui.theme.KeyboardAssistantTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val TAG = "MainActivity"
    private val viewModel: MainViewModel by viewModels()

    // Initialize keyboard dimensions
    init {
        KeyboardDimensionsInitializer.initialize()
    }

    // Permission launcher
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (allGranted) {
            // Permissions granted, can start scanning
            Log.d(TAG, "Permissions granted, starting scan")
            viewModel.startScan()
        } else {
            Log.e(TAG, "Permissions denied: ${permissions.entries}")
        }
    }

    // Bluetooth bond state change receiver
    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action
            if (action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }

                val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                val previousBondState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)

                Log.d(TAG, "Bond state changed from $previousBondState to $bondState for device: ${device?.address}")

                // Forward bond state changes to the BleService
                viewModel.handleBondStateChanged(device, bondState)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Register for bond state changes
        val bondFilter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        registerReceiver(bondStateReceiver, bondFilter)

        // Handle special intents from BleService
        handleBleServiceIntent(intent)

        // Check for interrupted sync operations and resume if needed
        if (viewModel.isSyncAttemptInProgress()) {
            Log.d(TAG, "Detected interrupted sync attempt, resuming sync operation...")
            viewModel.syncKeyboard()
        }

        setContent {
            KeyboardAssistantTheme {
                val snackbarHostState = remember { SnackbarHostState() }
                val userMessage by viewModel.userMessage.collectAsState()
                var pendingBackupFileName by rememberSaveable { mutableStateOf("") }
                val createBackupDocumentLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("application/json")
                ) { uri ->
                    val pendingFileName = pendingBackupFileName
                    pendingBackupFileName = ""
                    if (uri != null) {
                        val fileName = PasswordBackupExport.resolveResultFileName(
                            pendingFileName.takeIf { it.isNotBlank() }
                        )
                        viewModel.exportPasswordBackup(uri, fileName)
                    }
                }
                val openBackupDocumentLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        viewModel.importPasswordBackupFromUri(uri)
                    }
                }

                // Show snackbar when there's a user message
                LaunchedEffect(userMessage) {
                    userMessage?.let { message ->
                        snackbarHostState.showSnackbar(
                            message = message,
                            duration = SnackbarDuration.Long
                        )
                        viewModel.clearUserMessage()
                    }
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    snackbarHost = { SnackbarHost(snackbarHostState) }
                ) { innerPadding ->
                    SimplifiedMainScreen(
                        viewModel = viewModel,
                        onSyncClick = {
                            Log.d(TAG, "onSyncClick triggered")
                            requestBlePermissions()
                        },
                        onLongPressSyncButton = {
                            Log.d(TAG, "onLongPressSyncButton triggered")
                            viewModel.showDeviceSelectionDialog()
                        },
                        onExportBackupClick = {
                            if (viewModel.requestPasswordBackupExport()) {
                                val fileName = PasswordBackupExport.suggestFileName()
                                pendingBackupFileName = fileName
                                createBackupDocumentLauncher.launch(fileName)
                            }
                        },
                        onImportBackupClick = {
                            if (viewModel.requestPasswordBackupImport()) {
                                openBackupDocumentLauncher.launch(arrayOf("application/json"))
                            }
                        },
                        modifier = Modifier.padding(innerPadding)
                    )

                    // Device Selection Dialog
                    if (viewModel.showDeviceSelectionDialog.collectAsState().value) {
                        DeviceSelectionDialog(
                            isScanning = viewModel.isScanning.collectAsState().value,
                            devices = viewModel.discoveredDevices.collectAsState().value,
                            onStartScanClick = { viewModel.startScan() },
                            onStopScanClick = { viewModel.stopScan() },
                            onDeviceSelected = { address, name -> viewModel.setSyncTargetDevice(address, name) },
                            onDismiss = { viewModel.hideDeviceSelectionDialog() }
                        )
                    }

                    // Key Configuration Dialog
                    val selectedKey by viewModel.selectedKey.collectAsState()
                    val totalLayers by viewModel.totalLayers.collectAsState()
                    val currentLayer by viewModel.currentLayer.collectAsState()
                    val keyboardState by viewModel.keyboardState.collectAsState()

                    if (selectedKey != null) {
                        KeyConfigDialog(
                            key = selectedKey!!,
                            keyboardLayout = keyboardState.keyboardLayout,
                            totalLayers = totalLayers,
                            currentLayer = currentLayer,
                            onDismiss = { viewModel.selectKey(null) },
                            onUpdateKey = { key, layer, code ->
                                viewModel.updateKeyCode(key, layer, code)
                            }
                        )
                    }

                    // Disconnect Instructions Dialog
                    if (viewModel.showDisconnectInstructionsDialog.collectAsState().value) {
                        val disconnectData = viewModel.disconnectInstructionsData.collectAsState().value
                        if (disconnectData != null) {
                            DisconnectInstructionsDialog(
                                deviceName = disconnectData.deviceName,
                                onOkClick = { viewModel.openBluetoothSettingsFromDialog() },
                                onDismiss = { viewModel.hideDisconnectInstructionsDialog() }
                            )
                        }
                    }

                    // Saved Layouts Dialog
                    if (viewModel.showSavedLayoutsDialog.collectAsState().value) {
                        SavedLayoutsDialog(
                            savedLayouts = viewModel.savedLayouts.collectAsState().value,
                            onLoadLayout = { layoutName ->
                                viewModel.loadSavedLayout(layoutName)
                                viewModel.hideSavedLayoutsDialog()
                            },
                            onDeleteLayout = { layoutName -> viewModel.deleteSavedLayout(layoutName) },
                            onSaveNewLayout = { viewModel.showSaveLayoutDialog() },
                            onDismiss = { viewModel.hideSavedLayoutsDialog() }
                        )
                    }

                    // Save Layout Dialog
                    if (viewModel.showSaveLayoutDialog.collectAsState().value) {
                        SaveLayoutDialog(
                            onSaveLayout = { layoutName ->
                                viewModel.saveCurrentLayout(layoutName)
                                viewModel.hideSaveLayoutDialog()
                                viewModel.hideSavedLayoutsDialog()
                            },
                            onDismiss = { viewModel.hideSaveLayoutDialog() }
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Unregister receiver to prevent leaks
        try {
            bondStateReceiver?.let { receiver ->
                unregisterReceiver(receiver)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering receiver: ${e.message}")
        }

        // Make sure to disconnect when the activity is destroyed
        viewModel.disconnect()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            handleBleServiceIntent(intent)
        }
    }

    /**
     * Handle special intents from BleService
     */
    private fun handleBleServiceIntent(intent: Intent) {
        when (intent.action) {
            "com.example.keyboard_assistant.SHOW_DISCONNECT_INSTRUCTIONS" -> {
                val deviceAddress = intent.getStringExtra("deviceAddress") ?: "Unknown"
                val deviceName = intent.getStringExtra("deviceName") ?: "Unknown Device"
                viewModel.showDisconnectInstructionsDialog(deviceAddress, deviceName)
            }
        }
    }

    private fun requestBlePermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }

        requestPermissionLauncher.launch(permissions)
    }

    /**
     * Parse a JSON keyboard layout and add it to the repository
     */
    private fun addKeyboardLayoutFromJson(json: String): Boolean {
        return try {
            val layoutName = viewModel.addPhysicalLayoutFromJson(json)
            if (layoutName != null) {
                Log.d(TAG, "Successfully added keyboard layout: $layoutName")
                true
            } else {
                Log.e(TAG, "Failed to parse keyboard layout JSON")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing keyboard layout JSON", e)
            false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SimplifiedMainScreen(
    viewModel: MainViewModel,
    onSyncClick: () -> Unit,
    onLongPressSyncButton: () -> Unit,
    onExportBackupClick: () -> Unit,
    onImportBackupClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val keyboardState by viewModel.keyboardState.collectAsState()
    val currentLayer by viewModel.currentLayer.collectAsState()
    val totalLayers by viewModel.totalLayers.collectAsState()
    val syncTargetDevice by viewModel.syncTargetDevice.collectAsState()
    val selectedTab by viewModel.selectedTab.collectAsState()
    val macroState by viewModel.macroState.collectAsState()
    val passwordsState by viewModel.passwordsState.collectAsState()
    val isExportingBackup by viewModel.passwordsExporting.collectAsState()
    val localBackupStatus by viewModel.localBackupStatus.collectAsState()
    val passwordAdminSupported by viewModel.passwordAdminSupported.collectAsState()
    val passwordManagementState by viewModel.passwordManagementState.collectAsState()
    val vaultSyncState by viewModel.vaultSyncState.collectAsState()
    val pendingBackupImport by viewModel.pendingBackupImport.collectAsState()
    val pendingRestoreConfirmation by viewModel.pendingRestoreConfirmation.collectAsState()

    val coroutineScope = rememberCoroutineScope()

    // Track long press state
    var isLongPressing by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Tab Row
        TabRow(
            selectedTabIndex = selectedTab.ordinal,
            modifier = Modifier.fillMaxWidth()
        ) {
            Tab(
                selected = selectedTab == MainTab.KEYBOARD,
                onClick = { viewModel.setSelectedTab(MainTab.KEYBOARD) },
                text = { Text("Keyboard") }
            )
            Tab(
                selected = selectedTab == MainTab.MACROS,
                onClick = { viewModel.setSelectedTab(MainTab.MACROS) },
                text = { Text("Macros") }
            )
            Tab(
                selected = selectedTab == MainTab.PASSWORDS,
                onClick = { viewModel.setSelectedTab(MainTab.PASSWORDS) },
                text = { Text("Passwords") }
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Content area that fills most of the screen
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            when (selectedTab) {
                MainTab.KEYBOARD -> {
                    KeyboardLayoutView(
                        keyboardLayout = keyboardState.keyboardLayout,
                        currentLayer = currentLayer,
                        totalLayers = totalLayers,
                        onLayerChange = { viewModel.setCurrentLayer(it) },
                        onKeyClick = { viewModel.selectKey(it) },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                MainTab.MACROS -> {
                    MacroManagerView(
                        macroState = macroState,
                        onMacroUpdate = { macroId, content ->
                            viewModel.updateMacro(macroId, content)
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                MainTab.PASSWORDS -> {
                    PasswordsScreen(
                        state = passwordsState,
                        isExporting = isExportingBackup,
                        adminSupported = passwordAdminSupported,
                        managementState = passwordManagementState,
                        onRefresh = { viewModel.refreshPasswords() },
                        onExportBackup = onExportBackupClick,
                        onImportBackup = onImportBackupClick,
                        pendingBackupImport = pendingBackupImport,
                        onConfirmBackupImport = { viewModel.confirmPendingBackupImport() },
                        onCancelBackupImport = { viewModel.cancelPendingBackupImport() },
                        onClearManagementFeedback = { viewModel.clearPasswordManagementFeedback() },
                        onSetupVault = { localPassword ->
                            viewModel.setupPasswordVault(localPassword)
                        },
                        onAddPassword = { newName, generate, charsetMask, genLen, manualSecret, localPassword ->
                            viewModel.addPassword(
                                newName = newName,
                                generate = generate,
                                charsetMask = charsetMask,
                                genLen = genLen,
                                manualSecret = manualSecret,
                                localPassword = localPassword
                            )
                        },
                        onUpdatePassword = { targetName, rename, newName, replacePassword, generate, charsetMask, genLen, manualSecret, localPassword ->
                            viewModel.updatePassword(
                                targetName = targetName,
                                rename = rename,
                                newName = newName,
                                replacePassword = replacePassword,
                                generate = generate,
                                charsetMask = charsetMask,
                                genLen = genLen,
                                manualSecret = manualSecret,
                                localPassword = localPassword
                            )
                        },
                        onDeletePassword = { targetName, localPassword ->
                            viewModel.deletePassword(targetName, localPassword)
                        },
                        localBackupStatus = localBackupStatus,
                        vaultSyncState = vaultSyncState,
                        onUseKeyboardVersion = { viewModel.useKeyboardVersion() },
                        onConfirmLegacyMigration = { viewModel.confirmLegacyMigration() },
                        onCancelLegacyMigration = { viewModel.cancelLegacyMigration() },
                        onRestoreKeyboardFromLocal = { viewModel.restoreKeyboardFromLocalCache() },
                        pendingRestoreConfirmation = pendingRestoreConfirmation,
                        onConfirmRestoreKeyboardFromLocal = {
                            viewModel.confirmRestoreKeyboardFromLocal()
                        },
                        onCancelRestoreKeyboardFromLocal = {
                            viewModel.cancelRestoreKeyboardFromLocal()
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Buttons row - Sync and Saved Layouts buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Sync button
            SyncButton(
                syncStatus = keyboardState.syncStatus,
                isConnected = keyboardState.bleConnectionState is BleConnectionState.Connected,
                hasSyncTarget = syncTargetDevice != null,
                onClick = {
                    Log.d("MainActivity", "SyncButton onClick called")
                    viewModel.syncKeyboard()
                },
                onLongPress = {
                    Log.d("MainActivity", "SyncButton onLongPress called")
                    onLongPressSyncButton()
                },
                onPressStarted = { isLongPressing = true },
                onPressEnded = { isLongPressing = false },
                modifier = Modifier
                    .weight(1f)
                    .height(60.dp)
            )

            // Saved Layouts button (only show for keyboard tab)
            if (selectedTab == MainTab.KEYBOARD) {
                SavedLayoutsButton(
                    onClick = { viewModel.showSavedLayoutsDialog() },
                    modifier = Modifier
                        .width(60.dp)
                        .height(60.dp)
                )
            }
        }

        // Status text - shows detailed information only when syncing or error
        val totalModifications = keyboardState.modifiedKeysCount + viewModel.getModifiedMacrosCount()
        Text(
            text = when {
                // Show detailed connection state information during sync operations
                keyboardState.syncStatus == SyncStatus.SYNCING -> {
                    when (keyboardState.bleConnectionState) {
                        is BleConnectionState.Connecting -> {
                            "Connecting to ${(keyboardState.bleConnectionState as BleConnectionState.Connecting).deviceName}..."
                        }
                        is BleConnectionState.DiscoveringServices -> {
                            "Discovering services..."
                        }
                        is BleConnectionState.ReadingLayoutData -> {
                            val state = keyboardState.bleConnectionState as BleConnectionState.ReadingLayoutData
                            "Reading layout data... (${state.bytesRead} bytes)"
                        }
                        is BleConnectionState.ReadingKeycodeData -> {
                            val state = keyboardState.bleConnectionState as BleConnectionState.ReadingKeycodeData
                            "Reading keycode data... (${state.bytesRead} bytes)"
                        }
                        is BleConnectionState.ReadingMacroData -> {
                            val state = keyboardState.bleConnectionState as BleConnectionState.ReadingMacroData
                            "Reading macro data... (${state.bytesRead} bytes)"
                        }
                        is BleConnectionState.UpdatingLayout -> {
                            val state = keyboardState.bleConnectionState as BleConnectionState.UpdatingLayout
                            "Updating layout... (${state.currentChunk}/${state.totalChunks})"
                        }
                        else -> "Syncing..."
                    }
                }

                // Show error information
                keyboardState.syncStatus == SyncStatus.ERROR -> {
                    if (keyboardState.bleConnectionState is BleConnectionState.Error) {
                        val state = keyboardState.bleConnectionState as BleConnectionState.Error
                        state.message
                    } else {
                        "Sync failed, tap to retry"
                    }
                }

                // Show modified count when not syncing or in error
                else -> {
                    when {
                        totalModifications > 0 -> {
                            val keyText = if (keyboardState.modifiedKeysCount > 0) 
                                "${keyboardState.modifiedKeysCount} key${if (keyboardState.modifiedKeysCount == 1) "" else "s"}" else ""
                            val macroText = if (viewModel.getModifiedMacrosCount() > 0) 
                                "${viewModel.getModifiedMacrosCount()} macro${if (viewModel.getModifiedMacrosCount() == 1) "" else "s"}" else ""
                            
                            listOf(keyText, macroText).filter { it.isNotEmpty() }.joinToString(", ") + " modified"
                        }
                        else -> ""
                    }
                }
            },
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}

@Composable
fun SyncButton(
    syncStatus: SyncStatus,
    isConnected: Boolean,
    hasSyncTarget: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onPressStarted: () -> Unit,
    onPressEnded: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Define colors for different states
    val buttonColor by animateColorAsState(
        targetValue = when (syncStatus) {
            SyncStatus.SYNCED -> Color(0xFF4CAF50)  // Green
            SyncStatus.ERROR -> Color(0xFFE53935)   // Red
            else -> Color.White // White for NOT_SYNCED and SYNCING
        },
        label = "syncButtonColor"
    )

    val contentColor by animateColorAsState(
        targetValue = when (syncStatus) {
            SyncStatus.SYNCED -> Color.White
            SyncStatus.ERROR -> Color.White
            else -> Color(0xFF1E88E5) // Blue for NOT_SYNCED and SYNCING
        },
        label = "syncContentColor"
    )

    // Use Surface with combinedClickable modifier to handle both click types
    Surface(
        modifier = modifier
            .pointerInput(syncStatus) {
                if (syncStatus != SyncStatus.SYNCING) {
                    detectTapGestures(
                        onPress = {
                            Log.d("SyncButton", "Press detected")
                            onPressStarted()
                            try {
                                awaitRelease()
                            } finally {
                                onPressEnded()
                            }
                        },
                        onTap = {
                            Log.d("SyncButton", "Tap detected")
                            onClick()
                        },
                        onLongPress = {
                            Log.d("SyncButton", "Long press detected")
                            onLongPress()
                        }
                    )
                } else {
                    Log.d("SyncButton", "Sync in progress - ignoring user input")
                }
            },
        color = buttonColor,
        shape = MaterialTheme.shapes.small,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = "Sync",
                tint = contentColor,
                modifier = Modifier.size(24.dp)
            )

            Spacer(modifier = Modifier.width(8.dp))

            Text(
                text = when {
                    !hasSyncTarget -> "Select Keyboard"
                    syncStatus == SyncStatus.INIT -> "Tap to Sync"
                    syncStatus == SyncStatus.SYNCING -> "Syncing..."
                    syncStatus == SyncStatus.SYNCED -> "Synced"
                    syncStatus == SyncStatus.ERROR -> "Sync Failed"
                    else -> "Sync"
                },
                color = contentColor
            )
        }
    }
}

@Composable
fun DeviceSelectionDialog(
    isScanning: Boolean,
    devices: List<BluetoothDeviceInfo>,
    onStartScanClick: () -> Unit,
    onStopScanClick: () -> Unit,
    onDeviceSelected: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .width(320.dp)
            ) {
                Text(
                    text = "Select a Keyboard",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                Button(
                    onClick = if (isScanning) onStopScanClick else onStartScanClick,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isScanning) "Stop Scan" else "Scan for Keyboards")
                }

                Spacer(modifier = Modifier.height(8.dp))

                if (devices.isEmpty()) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                    ) {
                        Text(
                            text = if (isScanning) "Scanning..." else "No devices found",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(300.dp)
                    ) {
                        items(devices) { device ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onDeviceSelected(device.address, device.name) }
                                    .padding(vertical = 12.dp, horizontal = 8.dp)
                            ) {
                                Column {
                                    Text(text = device.name)
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = device.address,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Divider()
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Button(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text("Cancel")
                }
            }
        }
    }
}

@Composable
fun SavedLayoutsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clickable { onClick() },
        color = Color.White,
        shape = MaterialTheme.shapes.small,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.fillMaxSize()
        ) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = "Saved Layouts",
                tint = Color(0xFF1E88E5),
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
fun SavedLayoutsDialog(
    savedLayouts: List<SavedLayout>,
    onLoadLayout: (String) -> Unit,
    onDeleteLayout: (String) -> Unit,
    onSaveNewLayout: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.width(360.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Saved Layouts",
                        style = MaterialTheme.typography.headlineSmall
                    )

                    Button(
                        onClick = onSaveNewLayout,
                        modifier = Modifier.size(40.dp),
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = "Save Current Layout",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                if (savedLayouts.isEmpty()) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                    ) {
                        Text(
                            text = "No saved layouts",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(300.dp)
                    ) {
                        items(savedLayouts) { savedLayout ->
                            SavedLayoutItem(
                                savedLayout = savedLayout,
                                onLoad = { onLoadLayout(savedLayout.name) },
                                onDelete = { onDeleteLayout(savedLayout.name) }
                            )
                            if (savedLayout != savedLayouts.last()) {
                                Divider()
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Button(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text("Close")
                }
            }
        }
    }
}

@Composable
fun SavedLayoutItem(
    savedLayout: SavedLayout,
    onLoad: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onLoad() }
            .padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = savedLayout.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(4.dp))
            if (savedLayout.keyboardName != null) {
                Text(
                    text = "Keyboard: ${savedLayout.keyboardName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = "Saved: ${formatTimestamp(savedLayout.timestamp)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        IconButton(
            onClick = onDelete,
            modifier = Modifier.size(40.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = "Delete Layout",
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
fun SaveLayoutDialog(
    onSaveLayout: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var layoutName by remember { mutableStateOf("") }
    var showError by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .width(320.dp)
            ) {
                Text(
                    text = "Save Layout",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                OutlinedTextField(
                    value = layoutName,
                    onValueChange = {
                        layoutName = it
                        showError = false
                    },
                    label = { Text("Layout Name") },
                    singleLine = true,
                    isError = showError,
                    supportingText = if (showError) {
                        { Text("Please enter a layout name") }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    Button(
                        onClick = {
                            if (layoutName.trim().isNotEmpty()) {
                                onSaveLayout(layoutName.trim())
                            } else {
                                showError = true
                            }
                        }
                    ) {
                        Text("Save")
                    }
                }
            }
        }
    }
}

@Composable
fun DisconnectInstructionsDialog(
    deviceName: String,
    onOkClick: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .width(320.dp)
            ) {
                Text(
                    text = "Disconnect Required",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                Text(
                    text = "The device \"$deviceName\" is already connected at the system level. Please disconnect it manually in Bluetooth settings before connecting through this app.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    Button(onClick = onOkClick) {
                        Text("Open Bluetooth Settings")
                    }
                }
            }
        }
    }
}

/**
 * Format a timestamp to a readable string
 */
private fun formatTimestamp(timestamp: Long): String {
    val now = System.currentTimeMillis()
    val diff = now - timestamp

    return when {
        diff < 60 * 1000 -> "Just now"
        diff < 60 * 60 * 1000 -> "${diff / (60 * 1000)} min ago"
        diff < 24 * 60 * 60 * 1000 -> "${diff / (60 * 60 * 1000)} hours ago"
        diff < 7 * 24 * 60 * 60 * 1000 -> "${diff / (24 * 60 * 60 * 1000)} days ago"
        else -> {
            val date = java.util.Date(timestamp)
            java.text.SimpleDateFormat("MMM dd, yyyy", java.util.Locale.getDefault()).format(date)
        }
    }
}