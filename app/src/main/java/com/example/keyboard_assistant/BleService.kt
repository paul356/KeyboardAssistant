package com.example.keyboard_assistant

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.ActivityCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

data class BluetoothDeviceInfo(
    val device: BluetoothDevice,
    val name: String,
    val address: String
)

class BleService(private val context: Context) {
    private val TAG = "BleService"
    
    // UUIDs for the service and characteristics
    private val serviceUuid = UUID.fromString("0000181c-0000-1000-8000-00805f9b34fb")
    private val layoutUuid = UUID.fromString("0000def1-0000-1000-8000-00805f9b34fb")
    private val keycodesUuid = UUID.fromString("0000def2-0000-1000-8000-00805f9b34fb")
    
    // Bluetooth manager and adapter
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter = bluetoothManager.adapter
    private var bluetoothGatt: BluetoothGatt? = null
    private var bluetoothScanner: BluetoothLeScanner? = null
    
    // State flows to expose the characteristic values
    private val _layoutData = MutableStateFlow<String?>(null)
    val layoutData = _layoutData.asStateFlow()
    
    private val _keycodesData = MutableStateFlow<String?>(null)
    val keycodesData = _keycodesData.asStateFlow()
    
    // Status of scanning and connection
    private val _isScanning = MutableStateFlow(false)
    val isScanning = _isScanning.asStateFlow()
    
    private val _connectionStatus = MutableStateFlow("Disconnected")
    val connectionStatus = _connectionStatus.asStateFlow()
    
    // Discovered devices list
    private val _discoveredDevices = MutableStateFlow<List<BluetoothDeviceInfo>>(emptyList())
    val discoveredDevices = _discoveredDevices.asStateFlow()
    
    // Queue for characteristic read operations
    private val characteristicReadQueue = ConcurrentLinkedQueue<UUID>()
    
    // Data buffers for multi-chunk characteristics
    private val layoutDataBuffer = StringBuilder()
    private val keycodesDataBuffer = StringBuilder()
    private var currentReading: UUID? = null
    
    init {
        bluetoothScanner = bluetoothAdapter.bluetoothLeScanner
    }
    
    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!hasRequiredPermissions()) {
            _connectionStatus.value = "Missing permissions"
            return
        }
        
        // Clear previous device list
        _discoveredDevices.value = emptyList()
        
        _isScanning.value = true
        _connectionStatus.value = "Scanning..."
        
        bluetoothScanner?.startScan(scanCallback)
    }
    
    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!hasRequiredPermissions()) return
        
        bluetoothScanner?.stopScan(scanCallback)
        _isScanning.value = false
        
        if (_discoveredDevices.value.isEmpty()) {
            _connectionStatus.value = "No devices found"
        } else {
            _connectionStatus.value = "Please select a device"
        }
    }
    
    @SuppressLint("MissingPermission")
    fun connectToDevice(deviceAddress: String) {
        if (!hasRequiredPermissions()) {
            _connectionStatus.value = "Missing permissions"
            return
        }
        
        val device = _discoveredDevices.value.find { it.address == deviceAddress }?.device
        if (device != null) {
            _connectionStatus.value = "Connecting..."
            device.connectGatt(context, false, gattCallback)
        } else {
            _connectionStatus.value = "Device not found"
        }
    }
    
    @SuppressLint("MissingPermission")
    fun disconnect() {
        if (!hasRequiredPermissions()) return
        
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        _connectionStatus.value = "Disconnected"
    }
    
    private fun hasRequiredPermissions(): Boolean {
        return ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == 
                PackageManager.PERMISSION_GRANTED
    }
    
    @SuppressLint("MissingPermission")
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!hasRequiredPermissions()) return
            
            val device = result.device
            val deviceName = device.name ?: "Unknown Device"
            val deviceAddress = device.address
            
            Log.d(TAG, "Found device: $deviceName ($deviceAddress)")
            
            // Add device to the list if not already present
            val currentList = _discoveredDevices.value.toMutableList()
            if (currentList.none { it.address == deviceAddress }) {
                currentList.add(BluetoothDeviceInfo(device, deviceName, deviceAddress))
                _discoveredDevices.value = currentList
            }
        }
        
        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed with error: $errorCode")
            _isScanning.value = false
            _connectionStatus.value = "Scan failed: $errorCode"
        }
    }
    
    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.d(TAG, "Connected to GATT server")
                    _connectionStatus.value = "Connected, discovering services..."
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.d(TAG, "Disconnected from GATT server")
                    _connectionStatus.value = "Disconnected"
                }
            } else {
                Log.w(TAG, "Error $status encountered for connection state, disconnecting...")
                gatt.close()
                _connectionStatus.value = "Connection error: $status"
            }
        }
        
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Services discovered")
                _connectionStatus.value = "Services discovered"
                bluetoothGatt = gatt
                
                // Queue characteristic reads
                characteristicReadQueue.clear()
                characteristicReadQueue.add(layoutUuid)
                characteristicReadQueue.add(keycodesUuid)
                
                // Reset data buffers
                layoutDataBuffer.clear()
                keycodesDataBuffer.clear()
                
                // Start reading the first characteristic
                startNextRead()
            } else {
                Log.w(TAG, "Service discovery failed with status: $status")
                _connectionStatus.value = "Service discovery failed: $status"
            }
        }
        
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val uuid = characteristic.uuid
                val data = String(value)
                
                when (uuid) {
                    layoutUuid -> {
                        if (value.isEmpty()) {
                            // Empty chunk means end of data
                            _layoutData.value = layoutDataBuffer.toString()
                            currentReading = null
                            startNextRead()
                        } else {
                            // Append data and continue reading
                            layoutDataBuffer.append(data)
                            readCharacteristic(gatt, characteristic)
                        }
                    }
                    keycodesUuid -> {
                        if (value.isEmpty()) {
                            // Empty chunk means end of data
                            _keycodesData.value = keycodesDataBuffer.toString()
                            currentReading = null
                            startNextRead()
                        } else {
                            // Append data and continue reading
                            keycodesDataBuffer.append(data)
                            readCharacteristic(gatt, characteristic)
                        }
                    }
                }
            } else {
                Log.e(TAG, "Characteristic read failed: $status")
                currentReading = null
                startNextRead()
            }
        }
        
        @SuppressLint("MissingPermission")
        private fun readCharacteristic(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (!hasRequiredPermissions()) return
            gatt.readCharacteristic(characteristic)
        }
    }
    
    @SuppressLint("MissingPermission")
    private fun startNextRead() {
        if (!hasRequiredPermissions()) return
        
        val gatt = bluetoothGatt ?: return
        
        if (currentReading == null && characteristicReadQueue.isNotEmpty()) {
            val nextUuid = characteristicReadQueue.poll()
            currentReading = nextUuid
            
            val service = gatt.getService(serviceUuid)
            if (service != null) {
                val characteristic = service.getCharacteristic(nextUuid)
                if (characteristic != null) {
                    Log.d(TAG, "Reading characteristic: $nextUuid")
                    _connectionStatus.value = "Reading characteristic..."
                    gatt.readCharacteristic(characteristic)
                } else {
                    Log.e(TAG, "Characteristic not found: $nextUuid")
                    currentReading = null
                    startNextRead()
                }
            } else {
                Log.e(TAG, "Service not found: $serviceUuid")
                _connectionStatus.value = "Service not found"
            }
        } else if (characteristicReadQueue.isEmpty() && currentReading == null) {
            _connectionStatus.value = "All data read successfully"
        }
    }
}