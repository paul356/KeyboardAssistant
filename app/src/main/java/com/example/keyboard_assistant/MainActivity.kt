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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.keyboard_assistant.ui.theme.KeyboardAssistantTheme

class MainActivity : ComponentActivity() {
    private val TAG = "MainActivity"
    private val viewModel: MainViewModel by viewModels()
    
    // Permission launcher
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (allGranted) {
            // Permissions granted, can start scanning
            viewModel.startScan()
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
                    MainScreen(
                        viewModel = viewModel,
                        onScanClick = { requestBlePermissions() },
                        onStopScanClick = { viewModel.stopScan() },
                        onDisconnectClick = { viewModel.disconnect() },
                        onDeviceClick = { deviceAddress -> viewModel.connectToDevice(deviceAddress) },
                        modifier = Modifier.padding(innerPadding)
                    )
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
}

@Composable
fun MainScreen(
    viewModel: MainViewModel,
    onScanClick: () -> Unit,
    onStopScanClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onDeviceClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val layoutData by viewModel.layoutData.collectAsState()
    val keycodesData by viewModel.keycodesData.collectAsState()
    val connectionStatus by viewModel.connectionStatus.collectAsState()
    val isScanning by viewModel.isScanning.collectAsState()
    val discoveredDevices by viewModel.discoveredDevices.collectAsState()
    
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Bluetooth Keyboard Assistant",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(bottom = 16.dp)
        )
        
        Text(
            text = "Status: $connectionStatus",
            fontSize = 16.sp,
            modifier = Modifier.padding(bottom = 16.dp)
        )
        
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            if (isScanning) {
                Button(onClick = onStopScanClick) {
                    Text(text = "Stop Scanning")
                }
            } else {
                Button(
                    onClick = onScanClick,
                    enabled = connectionStatus == "Disconnected" || connectionStatus == "No devices found" || connectionStatus == "Please select a device"
                ) {
                    Text(text = "Scan for Devices")
                }
            }
            
            Button(
                onClick = onDisconnectClick,
                enabled = connectionStatus != "Disconnected" && connectionStatus != "No devices found" && connectionStatus != "Please select a device"
            ) {
                Text(text = "Disconnect")
            }
        }
        
        // Device list - only show when we have devices and not connected
        if (discoveredDevices.isNotEmpty() && 
            (connectionStatus == "Disconnected" || connectionStatus == "Please select a device")) {
            DeviceList(
                devices = discoveredDevices,
                onDeviceClick = onDeviceClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp)
                    .padding(bottom = 16.dp)
            )
        }
        
        // Layout Data Section
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            DataSection(
                title = "Layout",
                data = layoutData,
                modifier = Modifier.padding(bottom = 16.dp)
            )
            
            // Keycodes Data Section
            DataSection(
                title = "Keycodes",
                data = keycodesData,
                modifier = Modifier.padding(bottom = 16.dp)
            )
        }
    }
}

@Composable
fun DeviceList(
    devices: List<BluetoothDeviceInfo>,
    onDeviceClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = "Select a device:",
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.medium
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize()
            ) {
                items(devices) { device ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onDeviceClick(device.address) }
                            .padding(16.dp)
                    ) {
                        Column {
                            Text(
                                text = device.name,
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = device.address,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (devices.indexOf(device) < devices.size - 1) {
                        Divider()
                    }
                }
            }
        }
    }
}

@Composable
fun DataSection(
    title: String,
    data: String?,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
    ) {
        Text(
            text = title,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.medium
        ) {
            Text(
                text = data ?: "No data available",
                modifier = Modifier
                    .padding(16.dp)
                    .heightIn(min = 100.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
fun MainScreenPreview() {
    KeyboardAssistantTheme {
        MainScreen(
            viewModel = MainViewModel(Application()),
            onScanClick = {},
            onStopScanClick = {},
            onDisconnectClick = {},
            onDeviceClick = {},
            modifier = Modifier.padding(16.dp)
        )
    }
}