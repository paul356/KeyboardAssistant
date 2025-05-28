package com.example.keyboard_assistant

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

class BleService(private val context: Context) {
    private val TAG = "BleService"

    // UUIDs for the service and characteristics
    private val serviceUuid = UUID.fromString("0000181c-0000-1000-8000-00805f9b34fb")
    private val layoutUuid = UUID.fromString("0000def1-0000-1000-8000-00805f9b34fb")
    private val layoutOffsetUuid = UUID.fromString("0000def2-0000-1000-8000-00805f9b34fb") // Offset control for layout
    private val keycodesUuid = UUID.fromString("0000def3-0000-1000-8000-00805f9b34fb") // Changed from def2 to def3
    private val keycodesOffsetUuid = UUID.fromString("0000def4-0000-1000-8000-00805f9b34fb") // Offset control for keycodes
    
    // UUID for layout update (for writing updated layouts back to the keyboard)
    private val layoutUpdateUuid = UUID.fromString("0000dff1-0000-1000-8000-00805f9b34fb")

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
    
    // Sync update state
    private val _syncUpdateStatus = MutableStateFlow<String>("NOT_CONNECTED")
    val syncUpdateStatus = _syncUpdateStatus.asStateFlow()

    // Queue for characteristic read operations
    private val characteristicReadQueue = ConcurrentLinkedQueue<UUID>()

    // Data buffers for multi-chunk characteristics
    private val layoutDataBuffer = StringBuilder()
    private val keycodesDataBuffer = StringBuilder()
    private var currentReading: UUID? = null

    // Offset tracking for large characteristic values
    private var currentOffset = 0
    private val handler = Handler(Looper.getMainLooper())

    // Constants
    private val READ_TIMEOUT_MS = 15000L // 15 second timeout for reads
    private val MAX_MTU_SIZE = 512 // Attempt to request a larger MTU for better performance
    private val BOND_TIMEOUT_MS = 20000L // 20 second timeout for bonding

    // Security and connection flags
    private var isBonding = false
    private var pendingRead: BluetoothGattCharacteristic? = null
    private var readRetryCount = 0
    private val MAX_READ_RETRIES = 3

    // Data reading state
    private var readingByteBuffer = mutableListOf<Byte>() // Buffer for binary data
    private var pendingOffsetWrite = false // Tracks if we're waiting for an offset write to complete
    
    // Layout update state
    private var layoutUpdateData: String? = null
    private var updateChunks = mutableListOf<ByteArray>()
    private var currentUpdateChunkIndex = 0

    init {
        bluetoothScanner = bluetoothAdapter.bluetoothLeScanner
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!hasRequiredPermissions()) {
            _connectionStatus.value = "Missing permissions"
            Log.e(TAG, "Cannot start scan: missing permissions")
            return
        }

        // Check Bluetooth adapter status
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            _connectionStatus.value = "Bluetooth disabled"
            Log.e(TAG, "Cannot start scan: Bluetooth adapter is null or disabled")
            return
        }

        // Clear previous device list
        _discoveredDevices.value = emptyList()

        _isScanning.value = true
        _connectionStatus.value = "Scanning..."
        Log.d(TAG, "Starting BLE scan...")

        try {
            bluetoothScanner?.startScan(scanCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting scan: ${e.message}", e)
            _connectionStatus.value = "Scan error: ${e.message}"
            _isScanning.value = false
        }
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
            Log.e(TAG, "Cannot connect: missing permissions")
            return
        }

        // Try to find the device in our discovered devices list
        val device = _discoveredDevices.value.find { it.address == deviceAddress }?.device
        if (device != null) {
            _connectionStatus.value = "Connecting..."
            Log.d(TAG, "Found device in discovered devices, attempting to connect to $deviceAddress")

            try {
                // Connect with the appropriate transport method
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    // Use LE connection for Android 6.0+
                    Log.d(TAG, "Connecting using TRANSPORT_LE (Android 6.0+)")
                    device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                } else {
                    // Fallback for older versions
                    Log.d(TAG, "Connecting using default transport (older Android)")
                    device.connectGatt(context, false, gattCallback)
                }

                // Add a connection timeout
                handler.postDelayed({
                    if (_connectionStatus.value == "Connecting...") {
                        Log.e(TAG, "Connection timeout - device did not respond")
                        _connectionStatus.value = "Connection timeout"
                        _syncUpdateStatus.value = "ERROR"
                        
                        // Clean up GATT connection
                        bluetoothGatt?.close()
                        bluetoothGatt = null
                    }
                }, 10000) // 10 second timeout

                // Try to create a bond immediately if not already bonded
                if (device.bondState != BluetoothDevice.BOND_BONDED) {
                    Log.d(TAG, "Device not bonded, initiating bonding process")
                    val bondResult = device.createBond()
                    Log.d(TAG, "Bond initiation result: $bondResult")

                    if (bondResult) {
                        _connectionStatus.value = "Bonding..."
                        isBonding = true

                        // Set a timeout for bonding
                        handler.postDelayed({
                            if (isBonding) {
                                Log.e(TAG, "Bond timeout - continuing without bonding")
                                isBonding = false
                            }
                        }, BOND_TIMEOUT_MS)
                    }
                } else {
                    Log.d(TAG, "Device already bonded, skipping bond process")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error connecting to device: ${e.message}", e)
                _connectionStatus.value = "Connection error: ${e.message}"
            }
        } else {
            // If we can't find the device in our discovered list, try to get it directly from adapter
            try {
                Log.d(TAG, "Device not in discovered list, trying to get it from adapter")
                val directDevice = bluetoothAdapter.getRemoteDevice(deviceAddress)
                if (directDevice != null) {
                    Log.d(TAG, "Got device from adapter, attempting to connect")
                    _connectionStatus.value = "Connecting directly..."
                    
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        directDevice.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                    } else {
                        directDevice.connectGatt(context, false, gattCallback)
                    }
                    
                    // Add a connection timeout
                    handler.postDelayed({
                        if (_connectionStatus.value == "Connecting directly...") {
                            Log.e(TAG, "Direct connection timeout - device did not respond")
                            _connectionStatus.value = "Connection timeout"
                            _syncUpdateStatus.value = "ERROR"
                            
                            // Clean up GATT connection
                            bluetoothGatt?.close()
                            bluetoothGatt = null
                        }
                    }, 10000) // 10 second timeout
                } else {
                    Log.e(TAG, "Could not get device from adapter")
                    _connectionStatus.value = "Device not found"
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error getting device from adapter: ${e.message}", e)
                _connectionStatus.value = "Device error: ${e.message}"
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        if (!hasRequiredPermissions()) return

        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        _connectionStatus.value = "Disconnected"
        _layoutData.value = null // Clear layout data on disconnect
        _keycodesData.value = null // Clear keycodes data on disconnect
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
                currentList.add(BluetoothDeviceInfo(
                    device = device,
                    name = deviceName,
                    address = deviceAddress,
                    bondState = device.bondState
                ))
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
            Log.d(TAG, "onConnectionStateChange - status: $status, newState: $newState")

            if (status == BluetoothGatt.GATT_SUCCESS) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.d(TAG, "Connected to GATT server")

                    // Check bond state before proceeding
                    val bondState = gatt.device.bondState
                    Log.d(TAG, "Current bond state: $bondState")

                    if (bondState == BluetoothDevice.BOND_BONDED) {
                        isBonding = false

                        // No need to set encryption level - handled by system
                        Log.d(TAG, "Device already bonded, proceeding with MTU request")

                        _connectionStatus.value = "Connected, requesting MTU..."

                        // Request larger MTU first to handle larger characteristic values
                        gatt.requestMtu(MAX_MTU_SIZE)
                    } else if (bondState == BluetoothDevice.BOND_BONDING) {
                        _connectionStatus.value = "Bonding in progress..."
                        isBonding = true
                        // Wait for bonding to complete
                    } else {
                        // Try creating a bond if not already bonded
                        val bondResult = gatt.device.createBond()
                        if (bondResult) {
                            _connectionStatus.value = "Bonding..."
                            isBonding = true
                        } else {
                            // Proceed without bonding if createBond fails
                            _connectionStatus.value = "Connected, requesting MTU..."
                            gatt.requestMtu(MAX_MTU_SIZE)
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.d(TAG, "Disconnected from GATT server")
                    _connectionStatus.value = "Disconnected"
                    isBonding = false
                    pendingRead = null
                }
            } else {
                Log.w(TAG, "Error $status encountered for connection state, disconnecting...")
                gatt.close()
                _connectionStatus.value = "Connection error: $status"
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "MTU changed to: $mtu, status: $status")
            _connectionStatus.value = "Connected, discovering services..."

            // After MTU is negotiated, discover services
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Services discovered successfully")
                _connectionStatus.value = "Services discovered"
                bluetoothGatt = gatt

                // Log all discovered services and characteristics
                Log.d(TAG, "Discovered services:")
                gatt.services?.forEach { discoveredService ->
                    Log.d(TAG, "Service: ${discoveredService.uuid}")
                    discoveredService.characteristics?.forEach { discoveredChar ->
                        Log.d(TAG, "  |- Characteristic: ${discoveredChar.uuid}, " +
                              "properties: ${discoveredChar.properties}")
                    }
                }

                // Look specifically for our target service
                val targetService = gatt.getService(serviceUuid)
                if (targetService != null) {
                    Log.d(TAG, "Found target service: $serviceUuid")

                    // Check if our target characteristics exist
                    val layoutCharacteristic = targetService.getCharacteristic(layoutUuid)
                    val keycodesCharacteristic = targetService.getCharacteristic(keycodesUuid)
                    val layoutUpdateCharacteristic = targetService.getCharacteristic(layoutUpdateUuid)

                    Log.d(TAG, "Layout characteristic exists: ${layoutCharacteristic != null}")
                    Log.d(TAG, "Keycodes characteristic exists: ${keycodesCharacteristic != null}")
                    Log.d(TAG, "Layout update characteristic exists: ${layoutUpdateCharacteristic != null}")

                    // Reset data buffers
                    layoutDataBuffer.clear()
                    keycodesDataBuffer.clear()

                    // Prepare to read characteristics
                    characteristicReadQueue.clear()
                    characteristicReadQueue.add(layoutUuid)
                    characteristicReadQueue.add(keycodesUuid)

                    // If we have pending layout updates, process them
                    if (layoutUpdateData != null && layoutUpdateCharacteristic != null) {
                        sendLayoutUpdateChunks(gatt, layoutUpdateCharacteristic)
                    } else {
                        // Otherwise start normal characteristic read
                        startNextRead()
                    }
                } else {
                    Log.e(TAG, "Target service not found: $serviceUuid")
                    _connectionStatus.value = "Target service not found"
                }
            } else {
                Log.w(TAG, "Service discovery failed with status: $status")
                _connectionStatus.value = "Service discovery failed: $status"
            }
        }

        // Single implementation of onCharacteristicRead callback
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            Log.d(TAG, "onCharacteristicRead callback - UUID: ${characteristic.uuid}, status: $status")

            // Get the value from the characteristic
            val value = characteristic.value ?: ByteArray(0)

            // Call the common handler method
            handleCharacteristicRead(gatt, characteristic, value, status)
        }
        
        // Handle update status read
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            Log.d(TAG, "onCharacteristicChanged - UUID: ${characteristic.uuid}")
            
            // Note: There is no update status characteristic, so we don't need to handle any notifications
        }

        // Common handler for characteristic reads
        private fun handleCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            handler.removeCallbacksAndMessages(null) // Remove timeout handler

            Log.d(TAG, "Processing characteristic read - UUID: ${characteristic.uuid}, status: $status, size: ${value.size}")

            if (status == BluetoothGatt.GATT_SUCCESS) {
                // Add the data to our buffer
                readingByteBuffer.addAll(value.toList())

                // Log progress
                Log.d(TAG, "Read data: ${readingByteBuffer.size} bytes")
                _connectionStatus.value = "Reading data... (${readingByteBuffer.size} bytes)"

                // Process the data and move to next characteristic
                finalizeCharacteristicRead(characteristic)
            } else if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                       status == 0x85 /* GATT_INSUFFICIENT_ENCRYPTION */ ||
                       status == 0x86 /* Bonding required */) {

                Log.d(TAG, "Authentication required for read, initiating bonding")
                pendingRead = characteristic

                if (gatt.device.bondState != BluetoothDevice.BOND_BONDED) {
                    gatt.device.createBond()
                    isBonding = true
                    _connectionStatus.value = "Bonding required..."
                }
            } else {
                Log.e(TAG, "Characteristic read failed with status: $status")

                // Retry logic for failed reads
                if (readRetryCount < MAX_READ_RETRIES) {
                    handler.postDelayed({
                        readRetryCount++
                        Log.d(TAG, "Retrying read, attempt: $readRetryCount")
                        readCharacteristicWithRetry(gatt, characteristic)
                    }, 1000)
                } else {
                    // Move to next characteristic
                    currentReading = null
                    startNextRead()
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            Log.d(TAG, "onCharacteristicWrite - UUID: ${characteristic.uuid}, status: $status")

            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Characteristic written successfully")

                // Check if this is a layout update chunk
                if (characteristic.uuid == layoutUpdateUuid) {
                    // Send next chunk if available
                    if (currentUpdateChunkIndex < updateChunks.size - 1) {
                        currentUpdateChunkIndex++
                        Log.d(TAG, "Sending next chunk ${currentUpdateChunkIndex+1}/${updateChunks.size}")
                        sendNextUpdateChunk(gatt, characteristic)
                    } else {
                        // All chunks sent, mark the update as successful immediately
                        _connectionStatus.value = "Layout update successful"
                        Log.d(TAG, "All layout update chunks sent successfully, setting syncUpdateStatus to SUCCESS")
                        _syncUpdateStatus.value = "SUCCESS"
                        
                        // Clear update buffer
                        layoutUpdateData = null
                        updateChunks.clear()
                        currentUpdateChunkIndex = 0
                        
                        // Refresh layout data by reading the characteristic again
                        characteristicReadQueue.add(layoutUuid)
                        Log.d(TAG, "Added layoutUuid to read queue to refresh data")
                        startNextRead()
                    }
                }
                // Check if this was an offset write before a read
                else if (pendingOffsetWrite &&
                    (characteristic.uuid == layoutOffsetUuid || characteristic.uuid == keycodesOffsetUuid)) {

                    Log.d(TAG, "Offset value successfully written, proceeding with data read")
                    pendingOffsetWrite = false

                    // Determine which data characteristic to read based on which offset was written
                    val dataCharUuid = when (characteristic.uuid) {
                        layoutOffsetUuid -> layoutUuid
                        keycodesOffsetUuid -> keycodesUuid
                        else -> null
                    }

                    if (dataCharUuid != null) {
                        val service = gatt.getService(serviceUuid)
                        if (service != null) {
                            val dataChar = service.getCharacteristic(dataCharUuid)
                            if (dataChar != null) {
                                Log.d(TAG, "Reading data characteristic ${dataChar.uuid} after setting offset")
                                // Now read the actual data characteristic
                                val readResult = gatt.readCharacteristic(dataChar)
                                Log.d(TAG, "Read request after offset write result: $readResult")

                                if (!readResult) {
                                    Log.e(TAG, "Failed to read data characteristic after setting offset")
                                    currentReading = null
                                    startNextRead()
                                }
                            } else {
                                Log.e(TAG, "Data characteristic not found after setting offset")
                                currentReading = null
                                startNextRead()
                            }
                        } else {
                            Log.e(TAG, "Service not found when trying to read after offset")
                            currentReading = null
                            startNextRead()
                        }
                    } else {
                        Log.e(TAG, "Invalid offset characteristic UUID: ${characteristic.uuid}")
                        currentReading = null
                        startNextRead()
                    }
                }
            } else {
                Log.e(TAG, "Characteristic write failed with status: $status")

                // If this was a layout update chunk
                if (characteristic.uuid == layoutUpdateUuid) {
                    _connectionStatus.value = "Layout update failed"
                    Log.e(TAG, "Layout update failed, setting syncUpdateStatus to ERROR")
                    _syncUpdateStatus.value = "ERROR"
                }
                // If this was a failed offset write, move on to next characteristic
                else if (pendingOffsetWrite && (characteristic.uuid == layoutOffsetUuid || characteristic.uuid == keycodesOffsetUuid)) {
                    Log.e(TAG, "Offset write failed, skipping read operation")
                    pendingOffsetWrite = false
                    currentReading = null
                    startNextRead()
                }
            }
        }

        // Add descriptor write callback for notification setup
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            Log.d(TAG, "onDescriptorWrite - UUID: ${descriptor.uuid}, status: $status")

            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Descriptor written successfully - notifications should now be enabled")
            } else {
                Log.e(TAG, "Descriptor write failed with status: $status")

                // If notification setup fails, move to next characteristic
                currentReading = null
                startNextRead()
            }
        }
    }
    
    /**
     * Process layout update status sent from the keyboard
     */
    private fun handleLayoutUpdateStatus(status: Int) {
        Log.d(TAG, "Received layout update status: $status")
        
        when (status) {
            0 -> { // Success
                _syncUpdateStatus.value = "SUCCESS"
                _connectionStatus.value = "Layout update successful"
                
                // Clear update buffer
                layoutUpdateData = null
                updateChunks.clear()
                currentUpdateChunkIndex = 0
                
                // Refresh layout data by reading the characteristic again
                characteristicReadQueue.add(layoutUuid)
                startNextRead()
            }
            1 -> { // Version conflict
                _syncUpdateStatus.value = "VERSION_CONFLICT"
                _connectionStatus.value = "Layout version conflict, fetching latest"
                
                // Clear update buffer
                layoutUpdateData = null
                updateChunks.clear()
                currentUpdateChunkIndex = 0
                
                // Refresh layout data by reading the characteristic again
                characteristicReadQueue.add(layoutUuid)
                startNextRead()
            }
            else -> { // Other error
                _syncUpdateStatus.value = "ERROR"
                _connectionStatus.value = "Layout update failed: $status"
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startNextRead() {
        if (isBonding) {
            Log.d(TAG, "Waiting for bonding to complete before continuing")
            return
        }

        if (!hasRequiredPermissions()) {
            Log.e(TAG, "Missing permissions when trying to read characteristics")
            _connectionStatus.value = "Missing permissions for read"
            return
        }

        val gatt = bluetoothGatt
        if (gatt == null) {
            Log.e(TAG, "GATT connection is null when trying to read characteristics")
            _connectionStatus.value = "Connection lost"
            return
        }

        if (currentReading == null && characteristicReadQueue.isNotEmpty()) {
            val nextUuid = characteristicReadQueue.poll()
            currentReading = nextUuid
            readRetryCount = 0
            currentOffset = 0 // Reset offset for new characteristic
            readingByteBuffer.clear() // Clear buffer for new characteristic

            Log.d(TAG, "Starting read for characteristic: $nextUuid")

            val service = gatt.getService(serviceUuid)
            if (service != null) {
                val characteristic = service.getCharacteristic(nextUuid)
                if (characteristic != null) {
                    // Set more specific status based on which characteristic we're reading
                    _connectionStatus.value = if (nextUuid == layoutUuid) {
                        "Reading layout data..."
                    } else {
                        "Reading keycodes data..."
                    }

                    readCharacteristicWithRetry(gatt, characteristic)
                } else {
                    Log.e(TAG, "Characteristic not found: $nextUuid")
                    _connectionStatus.value = "Characteristic not found"
                    currentReading = null
                    startNextRead()
                }
            } else {
                Log.e(TAG, "Service not found: $serviceUuid")
                _connectionStatus.value = "Service not found"
                currentReading = null
            }
        } else if (characteristicReadQueue.isEmpty() && currentReading == null) {
            // All characteristics have been processed
            if (_layoutData.value == null && _keycodesData.value == null) {
                _connectionStatus.value = "Failed to read data"
            } else {
                _connectionStatus.value = "Connected"
                Log.d(TAG, "Final layout data: ${_layoutData.value?.take(100)}...")
                Log.d(TAG, "Final keycodes data: ${_keycodesData.value?.take(100)}...")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun readCharacteristicWithRetry(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        Log.d(TAG, "Attempting to read ${characteristic.uuid}, retry count: $readRetryCount")

        // Set read timeout
        handler.postDelayed({
            if (currentReading == characteristic.uuid) {
                Log.e(TAG, "Read timeout for characteristic: ${characteristic.uuid}")

                if (readRetryCount < MAX_READ_RETRIES) {
                    // Try again
                    readRetryCount++
                    Log.d(TAG, "Retrying read for ${characteristic.uuid}, attempt: $readRetryCount")
                    readCharacteristicWithRetry(gatt, characteristic)
                } else {
                    Log.e(TAG, "Maximum retries reached for ${characteristic.uuid}, moving to next")
                    currentReading = null
                    startNextRead()
                }
            }
        }, READ_TIMEOUT_MS)

        // First set the offset value before reading the characteristic
        // Always write the offset for target characteristics, even if offset is 0
        val isLayoutChar = characteristic.uuid == layoutUuid
        val isKeycodesChar = characteristic.uuid == keycodesUuid

        if (isLayoutChar || isKeycodesChar) {
            // Always set offset before reading to ensure a clean state
            writeOffsetBeforeRead(gatt, characteristic)
        } else {
            // For other characteristics, just read directly
            tryDirectRead(gatt, characteristic)
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeOffsetBeforeRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val offsetUuid = when (characteristic.uuid) {
            layoutUuid -> layoutOffsetUuid
            keycodesUuid -> keycodesOffsetUuid
            else -> null
        }

        if (offsetUuid == null) {
            Log.e(TAG, "Invalid characteristic for offset writing: ${characteristic.uuid}")
            tryDirectRead(gatt, characteristic)
            return
        }

        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e(TAG, "Service not found when trying to write offset")
            tryDirectRead(gatt, characteristic)
            return
        }

        val offsetChar = service.getCharacteristic(offsetUuid)
        if (offsetChar == null) {
            Log.e(TAG, "Offset characteristic not found: $offsetUuid")
            tryDirectRead(gatt, characteristic)
            return
        }

        // Always try to write the offset, even for keycodes characteristic first read
        // Create a byte array for the offset value (2 bytes, little-endian) since offsets are 16-bit
        val offsetBytes = ByteArray(2)
        offsetBytes[0] = (currentOffset and 0xFF).toByte()
        offsetBytes[1] = ((currentOffset shr 8) and 0xFF).toByte()

        Log.d(TAG, "Writing offset value $currentOffset to ${offsetChar.uuid}")

        // Set the value to the offset characteristic
        offsetChar.value = offsetBytes

        // Set flag indicating we're waiting for offset write to complete
        pendingOffsetWrite = true

        // Write the offset value
        val writeResult = gatt.writeCharacteristic(offsetChar)
        Log.d(TAG, "Write offset request result: $writeResult")

        if (!writeResult) {
            Log.e(TAG, "Failed to write offset value, falling back to direct read")
            pendingOffsetWrite = false
            tryDirectRead(gatt, characteristic)
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryDirectRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        Log.d(TAG, "Attempting direct read for ${characteristic.uuid}")

        val result = gatt.readCharacteristic(characteristic)
        Log.d(TAG, "Read request result: $result")

        if (!result) {
            // Try to determine why it failed
            val bondState = gatt.device.bondState
            Log.d(TAG, "Current bond state: $bondState")

            if (bondState != BluetoothDevice.BOND_BONDED) {
                // If not bonded, try bonding first
                Log.d(TAG, "Device not bonded, initiating bonding")
                pendingRead = characteristic
                val bondResult = gatt.device.createBond()
                if (bondResult) {
                    isBonding = true
                    _connectionStatus.value = "Bonding for auth..."
                    return // Wait for bonding to complete
                }
            }

            if (readRetryCount < MAX_READ_RETRIES) {
                // Add a delay and retry
                handler.postDelayed({
                    readRetryCount++
                    readCharacteristicWithRetry(gatt, characteristic)
                }, 1000) // Wait 1 second before retry
            } else {
                // Max retries reached, skip this characteristic
                Log.e(TAG, "Maximum retries reached, moving to next characteristic")
                handler.removeCallbacksAndMessages(null) // Cancel timeout
                currentReading = null
                startNextRead()
            }
        }
    }

    private fun finalizeCharacteristicRead(characteristic: BluetoothGattCharacteristic) {
        handler.removeCallbacksAndMessages(null) // Remove any pending timeouts

        val uuid = characteristic.uuid
        val valueSize = characteristic.value?.size ?: 0

        // Safety limit - stop reading if we've accumulated more than 4KB of data
        val MAX_ACCUMULATED_SIZE = 4 * 1024 // 4KB limit

        // Check if we received a zero-length response or a partial chunk
        val gatt = bluetoothGatt
        if (gatt != null && characteristic.value != null && characteristic.value.isNotEmpty()) {
            // We received actual data and not a zero-length response
            Log.d(TAG, "Read chunk complete (${readingByteBuffer.size} bytes so far), chunk size: $valueSize")

            // Store the previous offset for logging
            val previousOffset = currentOffset

            // Always increment by actual received data size for now, while we investigate
            currentOffset += valueSize

            // Log detailed offset information for investigation
            Log.d(TAG, "OFFSET INVESTIGATION - Characteristic: ${uuid}, " +
                      "Previous offset: $previousOffset, " +
                      "Current offset: $currentOffset, " +
                      "Received bytes: $valueSize, " +
                      "Total bytes read: ${readingByteBuffer.size}")

            // For the keycodes characteristic, add more detailed logging
            if (uuid == keycodesUuid) {
                Log.d(TAG, "KEYCODE INVESTIGATION - Writing offset value $currentOffset " +
                          "after reading $valueSize bytes from previous offset $previousOffset")
            }

            // Check if we've hit the safety limit
            if (readingByteBuffer.size >= MAX_ACCUMULATED_SIZE) {
                Log.d(TAG, "Reached safety limit of $MAX_ACCUMULATED_SIZE bytes, stopping read")
                // Continue with finalizing the characteristic read
            } else {
                // Schedule another read with increased offset
                // Removed delay to speed up app response
                readCharacteristicWithRetry(gatt, characteristic)
                return
            }
        } else {
            // Zero-length response indicates end of data
            Log.d(TAG, "Received zero-length response or empty value, reading complete")
        }

        // Convert accumulated bytes to string
        val data = try {
            String(readingByteBuffer.toByteArray())
        } catch (e: Exception) {
            Log.e(TAG, "Error converting accumulated buffer to string: ${e.message}")
            "Error: ${e.message}"
        }

        Log.d(TAG, "Finalizing read for ${uuid}, total bytes: ${readingByteBuffer.size}")

        when (uuid) {
            layoutUuid -> {
                // Store the complete data
                _layoutData.value = data
                Log.d(TAG, "Complete layout data read, length: ${data.length}")
            }
            keycodesUuid -> {
                // Store the complete data
                _keycodesData.value = data
                Log.d(TAG, "Complete keycodes data read, length: ${data.length}")
            }
        }

        // Reset reading state
        pendingOffsetWrite = false
        currentReading = null
        currentOffset = 0
        readingByteBuffer.clear()

        // Continue with next characteristic in queue
        Log.d(TAG, "Proceeding to next characteristic, queue size: ${characteristicReadQueue.size}")
        startNextRead()
    }

    // Handling for Bluetooth bonding receivers
    @SuppressLint("MissingPermission")
    fun handleBondStateChanged(device: BluetoothDevice?, state: Int) {
        Log.d(TAG, "Bond state changed to: $state for device: ${device?.address}")

        if (state == BluetoothDevice.BOND_BONDED) {
            Log.d(TAG, "Device bonded successfully")
            isBonding = false

            // If we had a pending read, retry it
            val gatt = bluetoothGatt
            val characteristic = pendingRead

            if (gatt != null && characteristic != null && device?.address == gatt.device.address) {
                Log.d(TAG, "Retrying read after bonding")
                handler.postDelayed({
                    val result = gatt.readCharacteristic(characteristic)
                    Log.d(TAG, "Retry read result: $result")

                    if (!result) {
                        // If retry fails, continue with next
                        pendingRead = null
                        currentReading = null
                        startNextRead()
                    }
                }, 1000) // Wait a second before retrying
            } else {
                // Continue with normal flow
                startNextRead()
            }
        } else if (state == BluetoothDevice.BOND_NONE && device?.address == bluetoothGatt?.device?.address) {
            Log.e(TAG, "Bonding failed")
            isBonding = false
            pendingRead = null

            // Continue anyway
            currentReading = null
            startNextRead()
        }
    }
    
    /**
     * Send layout update to the keyboard
     */
    @SuppressLint("MissingPermission")
    fun sendLayoutUpdate(layoutJson: String) {
        Log.d(TAG, "Preparing to send layout update: ${layoutJson.take(100)}...")
        
        layoutUpdateData = layoutJson
        _syncUpdateStatus.value = "SYNCING"  // Changed from null to "SYNCING"
        
        // Check if we're connected
        val gatt = bluetoothGatt
        if (gatt == null) {
            Log.e(TAG, "Not connected to device")
            _connectionStatus.value = "Not connected"
            _syncUpdateStatus.value = "ERROR"
            return
        }
        
        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e(TAG, "Service not found")
            _connectionStatus.value = "Service not found"
            _syncUpdateStatus.value = "ERROR"
            return
        }
        
        val layoutUpdateChar = service.getCharacteristic(layoutUpdateUuid)
        if (layoutUpdateChar == null) {
            Log.e(TAG, "Layout update characteristic not found")
            _connectionStatus.value = "Update characteristic not found"
            _syncUpdateStatus.value = "ERROR"
            return
        }
        
        // Prepare the layout data in chunks for sending
        prepareUpdateChunks(layoutJson)
        
        // Send the first chunk
        sendLayoutUpdateChunks(gatt, layoutUpdateChar)
    }
    
    /**
     * Split the layout JSON into chunks for sending
     */
    private fun prepareUpdateChunks(layoutJson: String) {
        val data = layoutJson.toByteArray()
        updateChunks.clear()
        currentUpdateChunkIndex = 0
        
        val chunkSize = 512 // Match with MTU size
        
        var offset = 0
        while (offset < data.size) {
            val remaining = data.size - offset
            val currentChunkSize = minOf(chunkSize, remaining)
            
            val chunk = ByteArray(currentChunkSize)
            System.arraycopy(data, offset, chunk, 0, currentChunkSize)
            
            updateChunks.add(chunk)
            offset += currentChunkSize
        }
        
        Log.d(TAG, "Layout update split into ${updateChunks.size} chunks")
    }
    
    /**
     * Send layout update chunks
     */
    @SuppressLint("MissingPermission")
    private fun sendLayoutUpdateChunks(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (updateChunks.isEmpty()) {
            Log.e(TAG, "No update chunks to send")
            _connectionStatus.value = "No update data"
            return
        }
        
        // Start with the first chunk
        currentUpdateChunkIndex = 0
        sendNextUpdateChunk(gatt, characteristic)
    }
    
    /**
     * Send the next layout update chunk
     */
    @SuppressLint("MissingPermission")
    private fun sendNextUpdateChunk(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (currentUpdateChunkIndex >= updateChunks.size) {
            Log.d(TAG, "All layout update chunks sent")
            return
        }
        
        val chunk = updateChunks[currentUpdateChunkIndex]
        characteristic.value = chunk
        
        _connectionStatus.value = "Sending layout update (${currentUpdateChunkIndex + 1}/${updateChunks.size})..."
        
        val writeResult = gatt.writeCharacteristic(characteristic)
        Log.d(TAG, "Write layout update chunk result: $writeResult")
        
        if (!writeResult) {
            Log.e(TAG, "Failed to send layout update chunk")
            _connectionStatus.value = "Failed to send layout update"
            _syncUpdateStatus.value = "ERROR"
        }
    }

    /**
     * Request a fresh read of the keyboard's layout and keycodes data
     * This can be called when we want to refresh the data without disconnecting
     */
    fun refreshKeyboardData() {
        Log.d(TAG, "Refreshing keyboard data")
        
        // Clear any existing state
        currentReading = null
        readRetryCount = 0
        currentOffset = 0
        readingByteBuffer.clear()
        
        // Prepare to read characteristics
        characteristicReadQueue.clear()
        characteristicReadQueue.add(layoutUuid)
        characteristicReadQueue.add(keycodesUuid)
        
        // Start reading
        startNextRead()
    }
}
