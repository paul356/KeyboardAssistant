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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

        setContent {
            KeyboardAssistantTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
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
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Unregister receiver to prevent leaks
        try {
            unregisterReceiver(bondStateReceiver)
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering receiver: ${e.message}")
        }

        // Make sure to disconnect when the activity is destroyed
        viewModel.disconnect()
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
    modifier: Modifier = Modifier
) {
    val keyboardState by viewModel.keyboardState.collectAsState()
    val currentLayer by viewModel.currentLayer.collectAsState()
    val totalLayers by viewModel.totalLayers.collectAsState()
    val syncTargetDevice by viewModel.syncTargetDevice.collectAsState()

    val coroutineScope = rememberCoroutineScope()

    // Track long press state
    var isLongPressing by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Keyboard layout fills most of the screen
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            // Get the selected physical layout name
            val physicalLayoutName by viewModel.selectedPhysicalLayout.collectAsState()
            
            KeyboardLayoutView(
                keyboardLayout = keyboardState.keyboardLayout,
                currentLayer = currentLayer,
                totalLayers = totalLayers,
                onLayerChange = { viewModel.setCurrentLayer(it) },
                onKeyClick = { viewModel.selectKey(it) },
                physicalLayoutName = physicalLayoutName,
                modifier = Modifier.fillMaxSize()
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Layout selector dropdown 
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Physical Layout:",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(end = 8.dp)
            )
            
            val selectedLayout by viewModel.selectedPhysicalLayout.collectAsState()
            val availableLayouts = remember { viewModel.getAvailablePhysicalLayouts() }
            var dropdownExpanded by remember { mutableStateOf(false) }
            
            ExposedDropdownMenuBox(
                expanded = dropdownExpanded,
                onExpandedChange = { dropdownExpanded = it },
                modifier = Modifier.weight(1f)
            ) {
                OutlinedTextField(
                    value = selectedLayout ?: "None",
                    onValueChange = {},
                    readOnly = true,
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dropdownExpanded) },
                    modifier = Modifier
                        .menuAnchor()
                        .fillMaxWidth(),
                    singleLine = true
                )
                
                ExposedDropdownMenu(
                    expanded = dropdownExpanded,
                    onDismissRequest = { dropdownExpanded = false }
                ) {
                    // None option
                    DropdownMenuItem(
                        text = { Text("None") },
                        onClick = {
                            viewModel.setPhysicalLayout(null)
                            dropdownExpanded = false
                        }
                    )
                    
                    // Available layouts
                    availableLayouts.forEach { layout ->
                        DropdownMenuItem(
                            text = { Text(layout) },
                            onClick = {
                                viewModel.setPhysicalLayout(layout)
                                dropdownExpanded = false
                            }
                        )
                    }
                }
            }
        }
        
        // Sync button at the bottom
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
                .fillMaxWidth()
                .height(60.dp)
        )

        // Status text - shows detailed information only when syncing or error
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

                // Show modified keys count when not syncing or in error
                else -> {
                    if (keyboardState.modifiedKeysCount > 0) {
                        "${keyboardState.modifiedKeysCount} key${if (keyboardState.modifiedKeysCount == 1) "" else "s"} modified"
                    } else {
                        ""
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
            .pointerInput(Unit) {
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