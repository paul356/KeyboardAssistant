package com.example.keyboard_assistant

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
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
    private val layoutOffsetUuid = UUID.fromString("0000def2-0000-1000-8000-00805f9b34fb")
    private val keycodesUuid = UUID.fromString("0000def3-0000-1000-8000-00805f9b34fb")
    private val keycodesOffsetUuid = UUID.fromString("0000def4-0000-1000-8000-00805f9b34fb")
    private val layoutUpdateUuid = UUID.fromString("0000dff1-0000-1000-8000-00805f9b34fb")
    
    // Macro characteristic UUIDs
    private val macroIdUuid = UUID.fromString("0000e001-0000-1000-8000-00805f9b34fb")       // Macro ID characteristic (write-only)
    private val macroCharUuid = UUID.fromString("0000e002-0000-1000-8000-00805f9b34fb")     // Macro characteristic (read-only)
    private val macroOffsetUuid = UUID.fromString("0000e003-0000-1000-8000-00805f9b34fb")   // Macro offset characteristic (write-only)
    private val macroUpdateUuid = UUID.fromString("0000e004-0000-1000-8000-00805f9b34fb")   // Macro update characteristic (write-only)

    // Single connection state flow
    private val _connectionState = MutableStateFlow<BleConnectionState>(BleConnectionState.Disconnected)
    val connectionState = _connectionState.asStateFlow()

    // Bluetooth manager and adapter
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter = bluetoothManager.adapter
    private var bluetoothGatt: BluetoothGatt? = null
    private var bluetoothScanner: BluetoothLeScanner? = null

    // Queue for characteristic read operations
    private val characteristicReadQueue = ConcurrentLinkedQueue<UUID>()

    // Data reading state
    private var currentReading: UUID? = null
    private var readingByteBuffer = mutableListOf<Byte>()
    private var currentOffset = 0
    private var pendingOffsetWrite = false

    // Cached data to prevent loss between reads
    private var cachedLayoutData: String? = null
    private var cachedKeycodesData: String? = null
    private var cachedMacroData: Map<Int, String> = emptyMap() // Cache for all macro data (id -> content)

    // Layout update state
    private var layoutUpdateData: String? = null
    private var updateChunks = mutableListOf<ByteArray>()
    private var currentUpdateChunkIndex = 0

    // Macro reading state
    private var macroReadingQueue = mutableListOf<Int>() // Queue of macro IDs to read
    private var currentMacroReading: Int? = null

    // Macro update state
    private var macroUpdateData: Map<Int, String> = emptyMap() // macroId -> content
    private var macroUpdateQueue = mutableListOf<Int>() // Queue of macro IDs to update
    private var currentMacroUpdating: Int? = null

    // Security and connection flags
    private var isBonding = false
    private var readRetryCount = 0

    // Constants - Optimized for faster response
    private val READ_TIMEOUT_MS = 5000L  // Reduced from 15000ms to 5000ms
    private val MAX_MTU_SIZE = 512
    private val BOND_TIMEOUT_MS = 10000L // Reduced from 20000ms to 10000ms
    private val MAX_READ_RETRIES = 2     // Reduced from 3 to 2

    private val handler = Handler(Looper.getMainLooper())

    init {
        bluetoothScanner = bluetoothAdapter.bluetoothLeScanner
    }

    // Helper function to get current device address if connected
    private fun getCurrentDeviceAddress(): String? {
        return when (val state = _connectionState.value) {
            is BleConnectionState.Connected -> state.deviceAddress
            is BleConnectionState.Connecting -> state.deviceAddress
            is BleConnectionState.DiscoveringServices -> state.deviceAddress
            is BleConnectionState.ReadingLayoutData -> state.deviceAddress
            is BleConnectionState.ReadingKeycodeData -> state.deviceAddress
            is BleConnectionState.ReadingMacroData -> state.deviceAddress
            is BleConnectionState.UpdatingLayout -> state.deviceAddress
            else -> null
        }
    }

    // Helper function to get current device name if connected
    private fun getCurrentDeviceName(): String {
        return when (val state = _connectionState.value) {
            is BleConnectionState.Connected -> state.deviceName
            is BleConnectionState.Connecting -> state.deviceName
            is BleConnectionState.DiscoveringServices -> state.deviceName
            is BleConnectionState.ReadingLayoutData -> state.deviceName
            is BleConnectionState.ReadingKeycodeData -> state.deviceName
            is BleConnectionState.ReadingMacroData -> state.deviceName
            is BleConnectionState.UpdatingLayout -> state.deviceName
            else -> "Unknown Device"
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!hasRequiredPermissions()) {
            Log.e(TAG, "startScan failed: Missing required permissions")
            _connectionState.value = BleConnectionState.Error("Missing permissions")
            return
        }

        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            Log.e(TAG, "startScan failed: Bluetooth adapter is null or disabled")
            _connectionState.value = BleConnectionState.Error("Bluetooth disabled")
            return
        }

        Log.d(TAG, "Starting BLE scan...")
        _connectionState.value = BleConnectionState.Scanning()

        try {
            bluetoothScanner?.startScan(scanCallback)
            Log.d(TAG, "BLE scan started successfully")
        } catch (e: Exception) {
            Log.e(TAG, "startScan failed with exception: ${e.message}", e)
            _connectionState.value = BleConnectionState.Error("Scan error: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!hasRequiredPermissions()) return

        bluetoothScanner?.stopScan(scanCallback)

        val devices = (_connectionState.value as? BleConnectionState.Scanning)?.devices ?: emptyList()
        if (devices.isEmpty()) {
            Log.w(TAG, "stopScan: No devices found during scan")
            _connectionState.value = BleConnectionState.Error("No devices found")
        } else {
            Log.d(TAG, "stopScan: Found ${devices.size} devices, returning to disconnected state")
            _connectionState.value = BleConnectionState.Disconnected
        }
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(deviceAddress: String, deviceName: String? = null) {
        if (!hasRequiredPermissions()) {
            Log.e(TAG, "connectToDevice failed: Missing required permissions")
            _connectionState.value = BleConnectionState.Error("Missing permissions")
            return
        }

        Log.d(TAG, "Attempting to connect to device: $deviceAddress (name: $deviceName)")

        // Try to find the device in our discovered devices to get the name
        val devices = (_connectionState.value as? BleConnectionState.Scanning)?.devices ?: emptyList()
        val deviceInfo = devices.find { it.address == deviceAddress }
        val finalDeviceName = deviceName ?: deviceInfo?.name ?: "Unknown Device"
        val device = deviceInfo?.device ?: bluetoothAdapter.getRemoteDevice(deviceAddress)

        // First check the bonding state before proceeding with connection
        when (device.bondState) {
            BluetoothDevice.BOND_NONE -> {
                // Not bonded yet, initiate bonding first
                Log.d(TAG, "Device not bonded, attempting to create bond before connecting...")
                _connectionState.value = BleConnectionState.Connecting(deviceAddress, finalDeviceName)

                isBonding = true
                val bondResult = device.createBond()

                if (bondResult) {
                    Log.d(TAG, "Bond creation initiated successfully")

                    // Set a timeout for bonding - if bonding doesn't complete in time, we'll consider it failed
                    handler.postDelayed({
                        if (isBonding) {
                            Log.w(TAG, "Bonding timeout after ${BOND_TIMEOUT_MS}ms")
                            isBonding = false
                            _connectionState.value = BleConnectionState.Error("Pairing timeout. Please try again.")
                        }
                    }, BOND_TIMEOUT_MS)

                    // Do not initiate connection here - wait for the bond state change receiver
                    // The connection will be initiated in handleBondStateChanged when bonding is successful
                } else {
                    Log.e(TAG, "Failed to initiate bonding process")
                    _connectionState.value = BleConnectionState.Error("Failed to initiate pairing")
                    isBonding = false
                }

                // Return early as we're waiting for bonding to complete
                return
            }

            BluetoothDevice.BOND_BONDING -> {
                // Already in the process of bonding, wait for it to complete
                Log.d(TAG, "Device is currently in the process of bonding, waiting...")
                _connectionState.value = BleConnectionState.Connecting(deviceAddress, finalDeviceName)
                isBonding = true

                // Set a timeout for bonding
                handler.postDelayed({
                    if (isBonding) {
                        Log.w(TAG, "Bonding timeout after ${BOND_TIMEOUT_MS}ms")
                        isBonding = false
                        _connectionState.value = BleConnectionState.Error("Pairing in progress timeout. Please try again.")
                    }
                }, BOND_TIMEOUT_MS)

                // Return early as we're waiting for bonding to complete
                return
            }

            BluetoothDevice.BOND_BONDED -> {
                // Already bonded, proceed with connection checks
                Log.d(TAG, "Device already bonded, proceeding with connection checks")

                // Check if device is already connected at system level before attempting app-level connection
                if (isDeviceConnectedAtSystemLevel(deviceAddress)) {
                    Log.w(TAG, "Device $deviceAddress is already connected at system level, attempting BLE disconnect first")

                    if (tryDisconnectBleDevice(deviceAddress)) {
                        Log.d(TAG, "Successfully initiated BLE-level disconnection, waiting before reconnection...")

                        // Wait for BLE disconnection to complete before attempting app-level connection
                        handler.postDelayed({
                            Log.d(TAG, "Retrying connection after BLE-level disconnection")
                            initiateAppLevelConnection(device, deviceAddress, finalDeviceName)
                        }, 2000) // Wait 2 seconds for disconnection to complete
                    } else {
                        Log.w(TAG, "BLE-level disconnect not available, showing disconnect instructions")
                        _connectionState.value = BleConnectionState.Error("Device is already connected.")

                        // Send intent to show disconnect instructions in the UI
                        sendDisconnectInstructionsIntent(deviceAddress, finalDeviceName)
                    }
                } else {
                    Log.d(TAG, "Device not connected at system level, proceeding with app-level connection")
                    initiateAppLevelConnection(device, deviceAddress, finalDeviceName)
                }
            }

            else -> {
                // Unknown bond state
                Log.e(TAG, "Unknown bond state: ${device.bondState} for device $deviceAddress")
                _connectionState.value = BleConnectionState.Error("Unknown bond state")
            }
        }
    }

    /**
     * Check if a device is connected at the system level using BluetoothProfile
     */
    @SuppressLint("MissingPermission")
    private fun isDeviceConnectedAtSystemLevel(deviceAddress: String): Boolean {
        if (!hasRequiredPermissions()) {
            Log.w(TAG, "Cannot check system-level connection: Missing permissions")
            return false
        }

        try {
            val device = bluetoothAdapter.getRemoteDevice(deviceAddress)

            // Check if device is connected via any Bluetooth profile
            var isConnected = false

            // Use getConnectedDevices directly from the public API
            // Check common Bluetooth profiles that keyboards might use
            val profilesToCheck = listOf(
                BluetoothProfile.GATT,
                BluetoothProfile.GATT_SERVER,
                BluetoothProfile.HID_DEVICE
            )

            for (profile in profilesToCheck) {
                try {
                    val connectedDevices = bluetoothManager.getConnectedDevices(profile)

                    if (connectedDevices.any { it.address == deviceAddress }) {
                        Log.d(TAG, "Device $deviceAddress found connected via profile $profile")
                        isConnected = true
                        break
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Could not check profile $profile: ${e.message}")
                }
            }

            Log.d(TAG, "System-level connection check for $deviceAddress: $isConnected")
            return isConnected

        } catch (e: Exception) {
            Log.e(TAG, "Error checking system-level connection: ${e.message}", e)
            return false
        }
    }

    /**
     * Attempt to disconnect a device connected by the system as HID input
     */
    @SuppressLint("MissingPermission")
    private fun tryDisconnectBleDevice(deviceAddress: String): Boolean {
        if (!hasRequiredPermissions()) {
            Log.w(TAG, "Cannot disconnect at BLE level: Missing permissions")
            return false
        }

        try {
            val device = bluetoothAdapter.getRemoteDevice(deviceAddress)

            // Try reflection-based disconnect() method ( Not working :-( )
            Log.d(TAG, "Attempting reflection-based disconnect method")
            try {
                val disconnectMethod = device.javaClass.getMethod("disconnect")
                val result = disconnectMethod.invoke(device) as Boolean
                Log.d(TAG, "Reflection disconnect method result: $result")
                if (result) {
                    return true
                }
            } catch (e: NoSuchMethodException) {
                Log.d(TAG, "Reflection disconnect method not available")
            } catch (e: Exception) {
                Log.w(TAG, "Reflection disconnect method failed: ${e.message}")
            }

            Log.d(TAG, "All HID disconnect methods failed or unavailable")
            return false

        } catch (e: Exception) {
            Log.e(TAG, "Error attempting HID-level disconnection: ${e.message}", e)
            return false
        }
    }

    /**
     * Send intent to MainActivity to show disconnect instructions dialog
     */
    private fun sendDisconnectInstructionsIntent(deviceAddress: String, deviceName: String) {
        try {
            val intent = Intent("com.example.keyboard_assistant.SHOW_DISCONNECT_INSTRUCTIONS")
            intent.putExtra("deviceAddress", deviceAddress)
            intent.putExtra("deviceName", deviceName)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            intent.setPackage(context.packageName)
            context.startActivity(intent)
            Log.d(TAG, "Sent disconnect instructions intent for device: $deviceName")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send disconnect instructions intent: ${e.message}", e)
        }
    }

    /**
     * Initiate the actual app-level GATT connection
     */
    @SuppressLint("MissingPermission")
    private fun initiateAppLevelConnection(device: BluetoothDevice?, deviceAddress: String, finalDeviceName: String) {
        // Update state to connecting with device name
        _connectionState.value = BleConnectionState.Connecting(deviceAddress, finalDeviceName)

        if (device != null) {
            try {
                Log.d(TAG, "Initiating GATT connection to ${device.address}")
                // Connect with the appropriate transport method
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                } else {
                    device.connectGatt(context, false, gattCallback)
                }

                // Add a connection timeout - reduced to 5 seconds
                handler.postDelayed({
                    if (_connectionState.value is BleConnectionState.Connecting) {
                        Log.e(TAG, "Connection timeout after 5 seconds for device: $deviceAddress")
                        _connectionState.value = BleConnectionState.Error("Connection timeout")

                        // Clean up GATT connection
                        bluetoothGatt?.close()
                        bluetoothGatt = null
                    }
                }, 5000) // 5 second timeout (reduced from 10 seconds)

                // No need to check for bonding here, as we've already done that in connectToDevice
                Log.d(TAG, "Device ${device.address} is already bonded, proceeding with connection")

            } catch (e: Exception) {
                Log.e(TAG, "connectToDevice failed with exception: ${e.message}", e)
                _connectionState.value = BleConnectionState.Error("Connection error: ${e.message}")
            }
        } else {
            Log.e(TAG, "connectToDevice failed: Device not found for address: $deviceAddress")
            _connectionState.value = BleConnectionState.Error("Device not found")
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        if (!hasRequiredPermissions()) return

        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null

        // Clear all operation state variables
        clearAllOperationState()

        _connectionState.value = BleConnectionState.Disconnected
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

            // Add device to the list if not already present
            val currentState = _connectionState.value
            if (currentState is BleConnectionState.Scanning) {
                val currentDevices = currentState.devices.toMutableList()
                if (currentDevices.none { it.address == deviceAddress }) {
                    currentDevices.add(BluetoothDeviceInfo(
                        device = device,
                        name = deviceName,
                        address = deviceAddress,
                        bondState = device.bondState
                    ))
                    _connectionState.value = BleConnectionState.Scanning(currentDevices)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "BLE scan failed with error code: $errorCode")
            _connectionState.value = BleConnectionState.Error("Scan failed: $errorCode")
        }
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val deviceAddress = gatt.device.address
            Log.d(TAG, "onConnectionStateChange: status=$status, newState=$newState, address=$deviceAddress")

            if (status == BluetoothGatt.GATT_SUCCESS) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.d(TAG, "Device successfully connected: $deviceAddress")
                    // Check bond state before proceeding
                    val bondState = gatt.device.bondState
                    Log.d(TAG, "Device bond state: $bondState")

                    if (bondState == BluetoothDevice.BOND_BONDED) {
                        Log.d(TAG, "Device is bonded, proceeding with MTU request")
                        isBonding = false

                        // Request larger MTU to handle larger characteristic values
                        gatt.requestMtu(MAX_MTU_SIZE)

                    } else if (bondState == BluetoothDevice.BOND_BONDING) {
                        Log.d(TAG, "Device is currently bonding, waiting...")
                        isBonding = true
                        // Wait for bonding to complete
                    } else {
                        Log.d(TAG, "Device not bonded, attempting to create bond")
                        // Try creating a bond if not already bonded
                        val bondResult = gatt.device.createBond()
                        if (bondResult) {
                            Log.d(TAG, "Bond creation initiated")
                            isBonding = true
                        } else {
                            Log.w(TAG, "Bond creation failed, proceeding without bonding")
                            // Proceed without bonding if createBond fails
                            gatt.requestMtu(MAX_MTU_SIZE)
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.d(TAG, "Device disconnected: $deviceAddress")
                    _connectionState.value = BleConnectionState.Disconnected
                    isBonding = false

                    // Clean up resources
                    gatt.close()
                }
            } else {
                Log.e(TAG, "Connection state change failed: status=$status, newState=$newState, address=$deviceAddress")
                gatt.close()
                _connectionState.value = BleConnectionState.Error("Connection error: $status")
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "MTU change failed: status=$status")
                _connectionState.value = BleConnectionState.Error("MTU change failed: $status")
                return
            }

            val deviceAddress = gatt.device.address
            val deviceName = getCurrentDeviceName()
            _connectionState.value = BleConnectionState.DiscoveringServices(deviceAddress, deviceName)

            // Discover services after MTU is negotiated
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val deviceAddress = gatt.device.address

            if (status == BluetoothGatt.GATT_SUCCESS) {
                bluetoothGatt = gatt

                // Look specifically for our target service
                val targetService = gatt.getService(serviceUuid)
                if (targetService != null) {
                    // Check characteristics
                    val layoutCharacteristic = targetService.getCharacteristic(layoutUuid)
                    val keycodesCharacteristic = targetService.getCharacteristic(keycodesUuid)
                    val layoutUpdateCharacteristic = targetService.getCharacteristic(layoutUpdateUuid)
                    val macroCharacteristic = targetService.getCharacteristic(macroCharUuid)

                    // Reset buffers and queues
                    readingByteBuffer.clear()
                    Log.d(TAG, "Cleared readingByteBuffer during service discovery")
                    characteristicReadQueue.clear()
                    characteristicReadQueue.add(layoutUuid)
                    characteristicReadQueue.add(keycodesUuid)

                    // Initialize macro reading queue (read all 32 macros)
                    macroReadingQueue.clear()
                    for (macroId in 0..31) {
                        macroReadingQueue.add(macroId)
                    }

                    // If we have pending layout updates, process them
                    if (layoutUpdateData != null && layoutUpdateCharacteristic != null) {
                        sendLayoutUpdateChunks(gatt, layoutUpdateCharacteristic)
                    }
                    // If we have pending macro updates, process them  
                    else if (macroUpdateData.isNotEmpty()) {
                        macroUpdateQueue.clear()
                        macroUpdateQueue.addAll(macroUpdateData.keys)
                        startNextMacroUpdate()
                    } else {
                        // Otherwise start normal characteristic read
                        startNextRead()
                    }
                } else {
                    Log.e(TAG, "Target service not found. Available services:")
                    _connectionState.value = BleConnectionState.Error("Target service not found")
                }
            } else {
                Log.e(TAG, "Service discovery failed: status=$status")
                _connectionState.value = BleConnectionState.Error("Service discovery failed: $status")
            }
        }

        // Single implementation of onCharacteristicRead callback
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            // Call the common handler method with an empty byte array if the operation failed
            // Using modern approach to handle characteristic values (avoiding deprecated value property)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                // We pass null for value since we'll get it in the callback from the GATT operation
                handleCharacteristicRead(gatt, characteristic, null, status)
            } else {
                // In case of failure, pass an empty byte array
                handleCharacteristicRead(gatt, characteristic, ByteArray(0), status)
            }
        }

        // Common handler for characteristic reads
        private fun handleCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray?,
            status: Int
        ) {
            val deviceAddress = gatt.device.address
            handler.removeCallbacksAndMessages(null) // Remove timeout handler

            if (status == BluetoothGatt.GATT_SUCCESS) {
                // Check if this is a macro read
                if (characteristic.uuid == macroCharUuid) {
                    handleMacroRead(characteristic, status)
                    return
                }

                // Get data using the modern API (using read operation result from callback)
                // If value is null, we need to read it directly from the GATT operation
                // Fix: We need to get the characteristic value when the value parameter is null
                val data = value ?: characteristic.value ?: ByteArray(0)

                // Add the data to our buffer
                readingByteBuffer.addAll(data.toList())
                Log.d(TAG, "Added ${data.size} bytes to buffer. Total buffer size: ${readingByteBuffer.size}")

                // Update reading state based on which characteristic we're reading
                if (characteristic.uuid == layoutUuid) {
                    _connectionState.value = BleConnectionState.ReadingLayoutData(
                        deviceAddress = deviceAddress,
                        deviceName = getCurrentDeviceName(),
                        bytesRead = readingByteBuffer.size
                    )
                } else if (characteristic.uuid == keycodesUuid) {
                    _connectionState.value = BleConnectionState.ReadingKeycodeData(
                        deviceAddress = deviceAddress,
                        deviceName = getCurrentDeviceName(),
                        bytesRead = readingByteBuffer.size
                    )
                }

                // Process the data and move to next characteristic
                finalizeCharacteristicRead(characteristic)
            } else if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                       status == 0x85 /* GATT_INSUFFICIENT_ENCRYPTION */ ||
                       status == 0x86 /* Bonding required */) {

                Log.w(TAG, "Characteristic read requires authentication/encryption/bonding. Status: $status")
                Log.e(TAG, "Device is not properly bonded. Cannot read characteristic ${characteristic.uuid}")

                // Skip this read attempt instead of trying to bond during read
                currentReading = null
                startNextRead()
            } else {
                Log.e(TAG, "Characteristic read failed. UUID: ${characteristic.uuid}, status: $status")
                // Retry logic for failed reads
                if (readRetryCount < MAX_READ_RETRIES) {
                    Log.w(TAG, "Retrying characteristic read. Attempt ${readRetryCount + 1}/${MAX_READ_RETRIES}")
                    handler.postDelayed({
                        readRetryCount++
                        readCharacteristicWithRetry(gatt, characteristic)
                    }, 1000)
                } else {
                    Log.e(TAG, "Max read retries reached for characteristic: ${characteristic.uuid}")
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
            val deviceAddress = gatt.device.address

            if (status == BluetoothGatt.GATT_SUCCESS) {
                // Check if this is a layout update chunk
                if (characteristic.uuid == layoutUpdateUuid) {
                    Log.d(TAG, "Layout update chunk ${currentUpdateChunkIndex + 1}/${updateChunks.size} write successful")
                    // Send next chunk if available
                    if (currentUpdateChunkIndex < updateChunks.size - 1) {
                        currentUpdateChunkIndex++
                        Log.d(TAG, "Moving to next chunk: ${currentUpdateChunkIndex + 1}/${updateChunks.size}")

                        // Update the state with current chunk information
                        _connectionState.value = BleConnectionState.UpdatingLayout(
                            deviceAddress = deviceAddress,
                            deviceName = getCurrentDeviceName(),
                            currentChunk = currentUpdateChunkIndex + 1,
                            totalChunks = updateChunks.size
                        )

                        sendNextUpdateChunk(gatt, characteristic)
                    } else {
                        // All chunks sent successfully
                        Log.d(TAG, "All layout update chunks sent successfully!")
                        layoutUpdateData = null
                        updateChunks.clear()
                        currentUpdateChunkIndex = 0

                        // Add 500ms delay before refreshing layout data
                        Log.d(TAG, "Layout update complete, waiting 500ms before refreshing layout data...")
                        handler.postDelayed({
                            Log.d(TAG, "Starting layout data refresh after delay...")
                            characteristicReadQueue.add(layoutUuid)
                            startNextRead()
                        }, 500)
                    }
                }
                // Check if this was an offset write before a read
                else if (pendingOffsetWrite &&
                    (characteristic.uuid == layoutOffsetUuid || characteristic.uuid == keycodesOffsetUuid)) {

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
                                val readResult = gatt.readCharacteristic(dataChar)

                                if (!readResult) {
                                    currentReading = null
                                    startNextRead()
                                }
                            } else {
                                currentReading = null
                                startNextRead()
                            }
                        } else {
                            currentReading = null
                            startNextRead()
                        }
                    } else {
                        currentReading = null
                        startNextRead()
                    }
                }
                // Check if this was a macro ID write for reading
                else if (characteristic.uuid == macroIdUuid && pendingMacroCallback != null) {
                    Log.d(TAG, "Macro ID write successful for reading")
                    val callback = pendingMacroCallback!!
                    pendingMacroCallback = null
                    callback(true)
                }
                // Check if this was a macro ID write for updating
                else if (characteristic.uuid == macroIdUuid && pendingMacroUpdateCallback != null) {
                    Log.d(TAG, "Macro ID write successful for updating")
                    val callback = pendingMacroUpdateCallback!!
                    pendingMacroUpdateCallback = null
                    callback(true)
                }
                // Check if this was a macro content update
                else if (characteristic.uuid == macroUpdateUuid) {
                    Log.d(TAG, "Macro content update successful for macro ${currentMacroUpdating}")
                    // Update our cached data
                    val macroId = currentMacroUpdating
                    if (macroId != null && macroUpdateData.containsKey(macroId)) {
                        val updatedMacroData = cachedMacroData.toMutableMap()
                        updatedMacroData[macroId] = macroUpdateData[macroId]!!
                        cachedMacroData = updatedMacroData
                    }
                    currentMacroUpdating = null
                    startNextMacroUpdate()
                }
            } else {
                // Handle different types of write failures
                if (characteristic.uuid == layoutUpdateUuid) {
                    _connectionState.value = BleConnectionState.Error("Layout update failed")
                } else if (pendingOffsetWrite &&
                         (characteristic.uuid == layoutOffsetUuid || characteristic.uuid == keycodesOffsetUuid)) {
                    pendingOffsetWrite = false
                    currentReading = null
                    startNextRead()
                } else if (characteristic.uuid == macroIdUuid) {
                    // Handle macro ID write failures
                    Log.e(TAG, "Macro ID write failed")
                    pendingMacroCallback?.invoke(false)
                    pendingMacroCallback = null
                    pendingMacroUpdateCallback?.invoke(false)
                    pendingMacroUpdateCallback = null
                } else if (characteristic.uuid == macroUpdateUuid) {
                    // Handle macro content write failures
                    Log.e(TAG, "Macro content write failed for macro ${currentMacroUpdating}")
                    currentMacroUpdating = null
                    startNextMacroUpdate()
                }
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                // If notification setup fails, move to next characteristic
                currentReading = null
                startNextRead()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startNextRead() {
        if (isBonding) {
            return
        }

        if (!hasRequiredPermissions()) {
            Log.e(TAG, "startNextRead failed: Missing required permissions")
            _connectionState.value = BleConnectionState.Error("Missing permissions for read")
            return
        }

        val gatt = bluetoothGatt
        if (gatt == null) {
            Log.e(TAG, "startNextRead failed: BluetoothGatt is null")
            _connectionState.value = BleConnectionState.Error("Connection lost")
            return
        }

        val deviceAddress = gatt.device.address
        val deviceName = getCurrentDeviceName()

        if (currentReading == null && characteristicReadQueue.isNotEmpty()) {
            val nextUuid = characteristicReadQueue.poll()
            currentReading = nextUuid
            readRetryCount = 0
            currentOffset = 0
            readingByteBuffer.clear()
            Log.d(TAG, "Cleared readingByteBuffer in startNextRead for ${nextUuid}")

            val service = gatt.getService(serviceUuid)
            if (service != null) {
                val characteristic = service.getCharacteristic(nextUuid)
                if (characteristic != null) {
                    // Update state based on which characteristic we're reading
                    if (nextUuid == layoutUuid) {
                        _connectionState.value = BleConnectionState.ReadingLayoutData(deviceAddress, deviceName, 0)
                    } else {
                        _connectionState.value = BleConnectionState.ReadingKeycodeData(deviceAddress, deviceName, 0)
                    }

                    readCharacteristicWithRetry(gatt, characteristic)
                } else {
                    Log.e(TAG, "Characteristic not found for UUID: $nextUuid")
                    _connectionState.value = BleConnectionState.Error("Characteristic not found")
                    currentReading = null
                    startNextRead()
                }
            } else {
                Log.e(TAG, "Service not found for UUID: $serviceUuid")
                _connectionState.value = BleConnectionState.Error("Service not found")
                currentReading = null
            }
        } else if (characteristicReadQueue.isEmpty() && currentReading == null) {
            // All standard characteristics have been processed, now read macros
            if (macroReadingQueue.isNotEmpty()) {
                Log.d(TAG, "Starting macro reading, ${macroReadingQueue.size} macros to read")
                startNextMacroRead()
            } else {
                // All characteristics and macros have been processed
                // Use our cached data to create the Connected state
                if (cachedLayoutData == null && cachedKeycodesData == null) {
                    Log.e(TAG, "Failed to read any data from device")
                    _connectionState.value = BleConnectionState.Error("Failed to read data")
                } else {
                    Log.d(TAG, "All characteristics read, moving to Connected state")
                    Log.d(TAG, "Layout data: ${cachedLayoutData?.length ?: 0} chars, Keycodes data: ${cachedKeycodesData?.length ?: 0} chars, Macros: ${cachedMacroData.size}")
                    val deviceName = getCurrentDeviceName()
                    _connectionState.value = BleConnectionState.Connected(
                        deviceAddress = deviceAddress,
                        deviceName = deviceName,
                        layoutData = cachedLayoutData,
                        keycodesData = cachedKeycodesData,
                        macroData = cachedMacroData
                    )
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun readCharacteristicWithRetry(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        // Set read timeout
        handler.postDelayed({
            if (currentReading == characteristic.uuid) {
                Log.w(TAG, "Read timeout for characteristic: ${characteristic.uuid}")
                if (readRetryCount < MAX_READ_RETRIES) {
                    Log.w(TAG, "Retrying read due to timeout. Attempt ${readRetryCount + 1}/${MAX_READ_RETRIES}")
                    readRetryCount++
                    readCharacteristicWithRetry(gatt, characteristic)
                } else {
                    Log.e(TAG, "Max read retries reached due to timeout for characteristic: ${characteristic.uuid}")
                    currentReading = null
                    startNextRead()
                }
            }
        }, READ_TIMEOUT_MS)

        // Handle different characteristic types
        val isLayoutChar = characteristic.uuid == layoutUuid
        val isKeycodesChar = characteristic.uuid == keycodesUuid

        if (isLayoutChar || isKeycodesChar) {
            writeOffsetBeforeRead(gatt, characteristic)
        } else {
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
            // For layout/keycode characteristics, skip to next characteristic instead of direct read fallback
            Log.w(TAG, "No offset UUID found for layout/keycode characteristic: ${characteristic.uuid}")
            currentReading = null
            startNextRead()
            return
        }

        val service = gatt.getService(serviceUuid)
        if (service == null) {
            // For layout/keycode characteristics, skip to next characteristic instead of direct read fallback
            Log.w(TAG, "Service not found for layout/keycode characteristic: ${characteristic.uuid}")
            currentReading = null
            startNextRead()
            return
        }

        val offsetChar = service.getCharacteristic(offsetUuid)
        if (offsetChar == null) {
            // For layout/keycode characteristics, skip to next characteristic instead of direct read fallback
            Log.w(TAG, "Offset characteristic not found for layout/keycode characteristic: ${characteristic.uuid}")
            currentReading = null
            startNextRead()
            return
        }

        // Create a byte array for the offset value (2 bytes, little-endian)
        val offsetBytes = ByteArray(2)
        offsetBytes[0] = (currentOffset and 0xFF).toByte()
        offsetBytes[1] = ((currentOffset shr 8) and 0xFF).toByte()

        pendingOffsetWrite = true

        // Fix deprecated API usage for Android 13+ (API 33+)
        var writeSuccess = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // For Android 13+, use the new writeCharacteristic method
            val writeResult = gatt.writeCharacteristic(
                offsetChar,
                offsetBytes,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            // In Android 13+, writeCharacteristic returns an int status code
            writeSuccess = (writeResult == 0) // 0 is GATT_SUCCESS
        } else {
            // For older Android versions, use the deprecated method
            @Suppress("DEPRECATION")
            offsetChar.value = offsetBytes

            @Suppress("DEPRECATION")
            writeSuccess = gatt.writeCharacteristic(offsetChar)
        }

        if (!writeSuccess) {
            Log.e(TAG, "Failed to write offset for characteristic: ${characteristic.uuid}")
            pendingOffsetWrite = false
            // Skip to next characteristic instead of trying direct read fallback
            currentReading = null
            startNextRead()
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryDirectRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        Log.d(TAG, "Attempting direct read of characteristic: ${characteristic.uuid}")
        val result = gatt.readCharacteristic(characteristic)

        if (!result) {
            Log.w(TAG, "Direct read failed for characteristic: ${characteristic.uuid}")
            val bondState = gatt.device.bondState
            Log.d(TAG, "Device bond state during failed read: $bondState")

            if (bondState != BluetoothDevice.BOND_BONDED) {
                // If not bonded, report error instead of attempting to bond during read
                Log.e(TAG, "Device not bonded. Cannot read characteristic ${characteristic.uuid}")
                // Skip to next read since we won't try to bond during reads
                currentReading = null
                startNextRead()
                return
            }

            if (readRetryCount < MAX_READ_RETRIES) {
                Log.w(TAG, "Retrying direct read. Attempt ${readRetryCount + 1}/${MAX_READ_RETRIES}")
                // Add a delay and retry
                handler.postDelayed({
                    readRetryCount++
                    readCharacteristicWithRetry(gatt, characteristic)
                }, 1000) // Wait 1 second before retry
            } else {
                Log.e(TAG, "Max retries reached for direct read of characteristic: ${characteristic.uuid}")
                // Max retries reached, skip this characteristic
                handler.removeCallbacksAndMessages(null) // Cancel timeout
                currentReading = null
                startNextRead()
            }
        } else {
            Log.d(TAG, "Direct read initiated successfully for characteristic: ${characteristic.uuid}")
        }
    }

    private fun finalizeCharacteristicRead(characteristic: BluetoothGattCharacteristic) {
        handler.removeCallbacksAndMessages(null) // Remove any pending timeouts

        val uuid = characteristic.uuid
        val valueSize = characteristic.value?.size ?: 0
        val deviceAddress = getCurrentDeviceAddress() ?: return

        // Safety limit - stop reading if we've accumulated more than 4KB of data
        val MAX_ACCUMULATED_SIZE = 4 * 1024

        // Check if we need to continue reading chunks
        val gatt = bluetoothGatt
        if (gatt != null && characteristic.value != null && characteristic.value.isNotEmpty()) {
            // Store the previous offset for logging
            val previousOffset = currentOffset
            currentOffset += valueSize

            // Update reading state
            if (uuid == layoutUuid) {
                _connectionState.value = BleConnectionState.ReadingLayoutData(deviceAddress, getCurrentDeviceName(), readingByteBuffer.size)
            } else if (uuid == keycodesUuid) {
                _connectionState.value = BleConnectionState.ReadingKeycodeData(deviceAddress, getCurrentDeviceName(), readingByteBuffer.size)
            }

            // Log chunk read progress
            Log.d(TAG, "Read chunk complete for ${uuid}, buffer size: ${readingByteBuffer.size} bytes, valueSize: ${valueSize}")

            // Check if we've hit the safety limit
            if (readingByteBuffer.size >= MAX_ACCUMULATED_SIZE) {
                Log.d(TAG, "Hit safety limit (${MAX_ACCUMULATED_SIZE} bytes), finishing read")
                // Continue with finalizing
            } else {
                // Continue reading next chunk
                Log.d(TAG, "Reading next chunk for ${uuid}")
                readCharacteristicWithRetry(gatt, characteristic)
                return
            }
        }

        // Convert accumulated bytes to string
        val data = try {
            val byteArray = readingByteBuffer.toByteArray()
            val result = String(byteArray)
            Log.d(TAG, "Converted ${byteArray.size} bytes to string, length: ${result.length} characters")
            result
        } catch (e: Exception) {
            Log.e(TAG, "Error converting bytes to string: ${e.message}")
            "Error: ${e.message}"
        }

        // Store the data in our cache variables based on characteristic UUID
        if (uuid == layoutUuid) {
            cachedLayoutData = data
            Log.d(TAG, "Updated cachedLayoutData: ${data.length} characters" +
                 (if (data.length > 20) ", starts with: ${data.substring(0, 20)}..." else ""))
        } else if (uuid == keycodesUuid) {
            cachedKeycodesData = data
            Log.d(TAG, "Updated cachedKeycodesData: ${data.length} characters" +
                 (if (data.length > 20) ", starts with: ${data.substring(0, 20)}..." else ""))
        }

        // Check if we have complete data
        if (characteristicReadQueue.isEmpty()) {
            Log.d(TAG, "All characteristics read, moving to Connected state")
            Log.d(TAG, "Layout data: ${cachedLayoutData?.length ?: 0} chars, Keycodes data: ${cachedKeycodesData?.length ?: 0} chars")
            _connectionState.value = BleConnectionState.Connected(
                deviceAddress = deviceAddress,
                deviceName = getCurrentDeviceName(),
                layoutData = cachedLayoutData,
                keycodesData = cachedKeycodesData,
                macroData = cachedMacroData
            )
        }

        // Reset reading state
        pendingOffsetWrite = false
        currentReading = null
        currentOffset = 0
        Log.d(TAG, "Finalizing read for ${uuid}, clearing buffer of ${readingByteBuffer.size} bytes")
        readingByteBuffer.clear()

        // Continue with next characteristic in queue
        startNextRead()
    }

    // Handling for Bluetooth bonding receivers
    @SuppressLint("MissingPermission")
    fun handleBondStateChanged(device: BluetoothDevice?, state: Int) {
        if (device == null) {
            Log.w(TAG, "handleBondStateChanged called with null device")
            return
        }

        val deviceAddress = device.address
        Log.d(TAG, "Bond state changed to: $state for device: $deviceAddress")

        if (state == BluetoothDevice.BOND_BONDED) {
            Log.d(TAG, "Device bonded successfully")
            isBonding = false

            // Get connection state to determine if this is a new connection or a read retry
            val connectionState = _connectionState.value
            val currentDeviceAddress = getCurrentDeviceAddress()
            // Get current device name from state
            val currentDeviceName = getCurrentDeviceName()

            // Check if we're in the connection process or in the middle of a read operation
            if (connectionState is BleConnectionState.Connecting &&
                currentDeviceAddress == deviceAddress &&
                bluetoothGatt == null) {
                // This bond completion is for a new connection attempt, proceed with connection
                Log.d(TAG, "Bond completed during connection process, proceeding with GATT connection")
                handler.postDelayed({
                    // Proceed with connection now that we're bonded
                    initiateAppLevelConnection(device, deviceAddress, currentDeviceName)
                }, 1000) // Small delay to ensure the bond has fully settled
            } else {
                // Continue with normal flow if needed
                if (currentReading != null) {
                    startNextRead()
                }
            }
        } else if (state == BluetoothDevice.BOND_BONDING) {
            // Bonding is in progress
            Log.d(TAG, "Bonding in progress for device: $deviceAddress")
            isBonding = true
        } else if (state == BluetoothDevice.BOND_NONE) {
            Log.e(TAG, "Bonding failed for connected device")
            // If this is our current connection, notify error
            _connectionState.value = BleConnectionState.Error("Pairing failed. Please try again.")

            // Reset flags
            isBonding = false
        }
    }

    /**
     * Send layout update to the keyboard
     */
    @SuppressLint("MissingPermission")
    fun sendLayoutUpdate(layoutJson: String) {
        Log.d(TAG, "sendLayoutUpdate called with ${layoutJson.length} bytes of data")
        val deviceAddress = getCurrentDeviceAddress()
        if (deviceAddress == null) {
            Log.e(TAG, "sendLayoutUpdate failed: Not connected")
            _connectionState.value = BleConnectionState.Error("Not connected")
            return
        }

        Log.d(TAG, "Setting layoutUpdateData and preparing chunks...")
        layoutUpdateData = layoutJson

        // Check if we're connected
        val gatt = bluetoothGatt
        if (gatt == null) {
            Log.e(TAG, "sendLayoutUpdate failed: GATT is null")
            _connectionState.value = BleConnectionState.Error("Not connected")
            return
        }

        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e(TAG, "sendLayoutUpdate failed: Service not found")
            _connectionState.value = BleConnectionState.Error("Service not found")
            return
        }

        val layoutUpdateChar = service.getCharacteristic(layoutUpdateUuid)
        if (layoutUpdateChar == null) {
            Log.e(TAG, "sendLayoutUpdate failed: Update characteristic not found")
            _connectionState.value = BleConnectionState.Error("Update characteristic not found")
            return
        }

        Log.d(TAG, "All checks passed, preparing update chunks...")
        // Prepare the layout data in chunks for sending
        prepareUpdateChunks(layoutJson)

        Log.d(TAG, "Starting to send ${updateChunks.size} chunks...")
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
        Log.d(TAG, "Preparing update chunks: ${data.size} bytes total, ${chunkSize} bytes per chunk")

        var offset = 0
        while (offset < data.size) {
            val remaining = data.size - offset
            val currentChunkSize = minOf(chunkSize, remaining)

            val chunk = ByteArray(currentChunkSize)
            System.arraycopy(data, offset, chunk, 0, currentChunkSize)

            updateChunks.add(chunk)
            offset += currentChunkSize
        }

        Log.d(TAG, "Created ${updateChunks.size} chunks for update")
    }

    /**
     * Send layout update chunks
     */
    @SuppressLint("MissingPermission")
    private fun sendLayoutUpdateChunks(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val deviceAddress = gatt.device.address

        if (updateChunks.isEmpty()) {
            Log.e(TAG, "sendLayoutUpdateChunks failed: No update data")
            _connectionState.value = BleConnectionState.Error("No update data")
            return
        }

        Log.d(TAG, "Starting to send ${updateChunks.size} layout update chunks")
        // Start with the first chunk
        currentUpdateChunkIndex = 0
        _connectionState.value = BleConnectionState.UpdatingLayout(
            deviceAddress = deviceAddress,
            currentChunk = 1,
            totalChunks = updateChunks.size
        )

        sendNextUpdateChunk(gatt, characteristic)
    }

    /**
     * Send the next layout update chunk
     */
    @SuppressLint("MissingPermission")
    private fun sendNextUpdateChunk(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val deviceAddress = gatt.device.address

        if (currentUpdateChunkIndex >= updateChunks.size) {
            Log.w(TAG, "sendNextUpdateChunk called but currentUpdateChunkIndex >= updateChunks.size")
            return
        }

        val chunk = updateChunks[currentUpdateChunkIndex]
        Log.d(TAG, "Sending chunk ${currentUpdateChunkIndex + 1}/${updateChunks.size} (${chunk.size} bytes)")

        // Update state with current chunk information
        _connectionState.value = BleConnectionState.UpdatingLayout(
            deviceAddress = deviceAddress,
            currentChunk = currentUpdateChunkIndex + 1,
            totalChunks = updateChunks.size
        )

        // Fix deprecated API usage for Android 13+ (API 33+)
        var writeSuccess = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // For Android 13+, use the new writeCharacteristic method that takes a value parameter
            val writeResult = gatt.writeCharacteristic(
                characteristic,
                chunk,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            // In Android 13+, writeCharacteristic returns an int status code
            writeSuccess = (writeResult == 0) // 0 is GATT_SUCCESS
            Log.d(TAG, "Android 13+ writeCharacteristic result: $writeResult")
        } else {
            // For older Android versions, use the deprecated method
            @Suppress("DEPRECATION")
            characteristic.value = chunk

            @Suppress("DEPRECATION")
            writeSuccess = gatt.writeCharacteristic(characteristic)
            Log.d(TAG, "Legacy writeCharacteristic result: $writeSuccess")
        }

        if (!writeSuccess) {
            Log.e(TAG, "Failed to write chunk ${currentUpdateChunkIndex + 1}/${updateChunks.size}")
            _connectionState.value = BleConnectionState.Error("Failed to send layout update")
        } else {
            Log.d(TAG, "Successfully initiated write for chunk ${currentUpdateChunkIndex + 1}/${updateChunks.size}")
        }
    }

    /**
     * Request a fresh read of the keyboard's layout and keycodes data
     */
    fun refreshKeyboardData() {
        Log.d(TAG, "Refreshing keyboard data")
        // Clear any existing state
        currentReading = null
        readRetryCount = 0
        pendingOffsetWrite = false
        currentOffset = 0
        readingByteBuffer.clear()
        cachedLayoutData = null
        cachedKeycodesData = null
        cachedMacroData = emptyMap()

        // Prepare to read characteristics
        characteristicReadQueue.clear()
        characteristicReadQueue.add(layoutUuid)
        characteristicReadQueue.add(keycodesUuid)
        
        // Initialize macro reading queue (read all 32 macros)
        macroReadingQueue.clear()
        for (macroId in 0..31) {
            macroReadingQueue.add(macroId)
        }

        // Start reading
        startNextRead()
    }

    // ===== MACRO OPERATIONS =====

    /**
     * Start reading the next macro in the queue
     */
    @SuppressLint("MissingPermission")
    private fun startNextMacroRead() {
        val gatt = bluetoothGatt
        if (gatt == null) {
            Log.e(TAG, "startNextMacroRead failed: BluetoothGatt is null")
            _connectionState.value = BleConnectionState.Error("Connection lost")
            return
        }

        if (macroReadingQueue.isEmpty()) {
            Log.d(TAG, "All macros read, moving to Connected state")
            finishDataReading()
            return
        }

        val macroId = macroReadingQueue.removeAt(0)
        currentMacroReading = macroId
        Log.d(TAG, "Reading macro $macroId, ${macroReadingQueue.size} remaining")

        // Update connection state to show macro reading progress
        val deviceAddress = getCurrentDeviceAddress() ?: return
        val deviceName = getCurrentDeviceName()
        val macrosRead = 32 - macroReadingQueue.size - 1 // -1 because we just removed one from queue
        _connectionState.value = BleConnectionState.ReadingMacroData(
            deviceAddress = deviceAddress,
            deviceName = deviceName,
            macrosRead = macrosRead,
            totalMacros = 32
        )

        // First write the macro ID
        writeMacroId(gatt, macroId) { success ->
            if (success) {
                // Then read the macro content
                readMacroContent(gatt)
            } else {
                Log.e(TAG, "Failed to write macro ID $macroId, skipping")
                currentMacroReading = null
                startNextMacroRead() // Try next macro
            }
        }
    }

    /**
     * Write macro ID to the macro ID characteristic
     */
    @SuppressLint("MissingPermission")
    private fun writeMacroId(gatt: BluetoothGatt, macroId: Int, callback: (Boolean) -> Unit) {
        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e(TAG, "Service not found for macro ID write")
            callback(false)
            return
        }

        val macroIdChar = service.getCharacteristic(macroIdUuid)
        if (macroIdChar == null) {
            Log.e(TAG, "Macro ID characteristic not found")
            callback(false)
            return
        }

        // Create byte array for macro ID (1 byte)
        val macroIdBytes = ByteArray(1)
        macroIdBytes[0] = macroId.toByte()

        // Store callback for onCharacteristicWrite
        pendingMacroCallback = callback

        // Write the macro ID
        var writeSuccess = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val writeResult = gatt.writeCharacteristic(
                macroIdChar,
                macroIdBytes,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            writeSuccess = (writeResult == 0)
        } else {
            @Suppress("DEPRECATION")
            macroIdChar.value = macroIdBytes
            @Suppress("DEPRECATION")
            writeSuccess = gatt.writeCharacteristic(macroIdChar)
        }

        if (!writeSuccess) {
            Log.e(TAG, "Failed to initiate macro ID write for macro $macroId")
            pendingMacroCallback = null
            callback(false)
        }
    }

    /**
     * Read macro content from the macro characteristic
     */
    @SuppressLint("MissingPermission")
    private fun readMacroContent(gatt: BluetoothGatt) {
        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e(TAG, "Service not found for macro content read")
            currentMacroReading = null
            startNextMacroRead()
            return
        }

        val macroChar = service.getCharacteristic(macroCharUuid)
        if (macroChar == null) {
            Log.e(TAG, "Macro characteristic not found")
            currentMacroReading = null
            startNextMacroRead()
            return
        }

        // Set up read timeout
        handler.postDelayed({
            if (currentMacroReading != null) {
                Log.w(TAG, "Macro read timeout for macro $currentMacroReading")
                currentMacroReading = null
                startNextMacroRead()
            }
        }, READ_TIMEOUT_MS)

        val readResult = gatt.readCharacteristic(macroChar)
        if (!readResult) {
            Log.e(TAG, "Failed to initiate macro content read")
            currentMacroReading = null
            startNextMacroRead()
        }
    }

    /**
     * Handle macro characteristic read result
     */
    private fun handleMacroRead(characteristic: BluetoothGattCharacteristic, status: Int) {
        handler.removeCallbacksAndMessages(null) // Remove timeout

        val macroId = currentMacroReading
        if (macroId == null) {
            Log.w(TAG, "Received macro read but no current macro reading")
            return
        }

        if (status == BluetoothGatt.GATT_SUCCESS) {
            val data = characteristic.value ?: ByteArray(0)
            val macroContent = String(data).trim()
            
            // Update cached macro data
            val updatedMacroData = cachedMacroData.toMutableMap()
            updatedMacroData[macroId] = macroContent
            cachedMacroData = updatedMacroData
            
            Log.d(TAG, "Read macro $macroId: ${macroContent.take(50)}${if (macroContent.length > 50) "..." else ""}")
        } else {
            Log.e(TAG, "Failed to read macro $macroId, status: $status")
        }

        currentMacroReading = null
        startNextMacroRead()
    }

    /**
     * Send macro updates to the keyboard
     */
    @SuppressLint("MissingPermission")
    fun sendMacroUpdates(macroUpdates: Map<Int, String>) {
        Log.d(TAG, "sendMacroUpdates called with ${macroUpdates.size} macros")
        val deviceAddress = getCurrentDeviceAddress()
        if (deviceAddress == null) {
            Log.e(TAG, "sendMacroUpdates failed: Not connected")
            _connectionState.value = BleConnectionState.Error("Not connected")
            return
        }

        if (macroUpdates.isEmpty()) {
            Log.d(TAG, "No macro updates to send")
            return
        }

        macroUpdateData = macroUpdates
        macroUpdateQueue.clear()
        macroUpdateQueue.addAll(macroUpdates.keys)

        Log.d(TAG, "Starting macro updates for ${macroUpdateQueue.size} macros")
        startNextMacroUpdate()
    }

    /**
     * Start updating the next macro in the queue
     */
    @SuppressLint("MissingPermission")
    private fun startNextMacroUpdate() {
        val gatt = bluetoothGatt
        if (gatt == null) {
            Log.e(TAG, "startNextMacroUpdate failed: BluetoothGatt is null")
            _connectionState.value = BleConnectionState.Error("Connection lost")
            return
        }

        if (macroUpdateQueue.isEmpty()) {
            Log.d(TAG, "All macro updates completed")
            // Clear update data
            macroUpdateData = emptyMap()
            currentMacroUpdating = null
            return
        }

        val macroId = macroUpdateQueue.removeAt(0)
        val macroContent = macroUpdateData[macroId] ?: ""
        currentMacroUpdating = macroId

        Log.d(TAG, "Updating macro $macroId with content: ${macroContent.take(50)}${if (macroContent.length > 50) "..." else ""}")

        // First write the macro ID
        writeMacroIdForUpdate(gatt, macroId) { success ->
            if (success) {
                // Then write the macro content
                writeMacroContent(gatt, macroContent)
            } else {
                Log.e(TAG, "Failed to write macro ID $macroId for update, skipping")
                currentMacroUpdating = null
                startNextMacroUpdate()
            }
        }
    }

    /**
     * Write macro ID for update operation
     */
    @SuppressLint("MissingPermission")
    private fun writeMacroIdForUpdate(gatt: BluetoothGatt, macroId: Int, callback: (Boolean) -> Unit) {
        val service = gatt.getService(serviceUuid)
        if (service == null) {
            callback(false)
            return
        }

        val macroIdChar = service.getCharacteristic(macroIdUuid)
        if (macroIdChar == null) {
            callback(false)
            return
        }

        val macroIdBytes = ByteArray(1)
        macroIdBytes[0] = macroId.toByte()

        pendingMacroUpdateCallback = callback

        var writeSuccess = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val writeResult = gatt.writeCharacteristic(
                macroIdChar,
                macroIdBytes,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            writeSuccess = (writeResult == 0)
        } else {
            @Suppress("DEPRECATION")
            macroIdChar.value = macroIdBytes
            @Suppress("DEPRECATION")
            writeSuccess = gatt.writeCharacteristic(macroIdChar)
        }

        if (!writeSuccess) {
            pendingMacroUpdateCallback = null
            callback(false)
        }
    }

    /**
     * Write macro content to the macro update characteristic
     */
    @SuppressLint("MissingPermission")
    private fun writeMacroContent(gatt: BluetoothGatt, content: String) {
        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e(TAG, "Service not found for macro content write")
            currentMacroUpdating = null
            startNextMacroUpdate()
            return
        }

        val macroUpdateChar = service.getCharacteristic(macroUpdateUuid)
        if (macroUpdateChar == null) {
            Log.e(TAG, "Macro update characteristic not found")
            currentMacroUpdating = null
            startNextMacroUpdate()
            return
        }

        val contentBytes = content.toByteArray()
        
        var writeSuccess = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val writeResult = gatt.writeCharacteristic(
                macroUpdateChar,
                contentBytes,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            writeSuccess = (writeResult == 0)
        } else {
            @Suppress("DEPRECATION")
            macroUpdateChar.value = contentBytes
            @Suppress("DEPRECATION")
            writeSuccess = gatt.writeCharacteristic(macroUpdateChar)
        }

        if (!writeSuccess) {
            Log.e(TAG, "Failed to write macro content for macro ${currentMacroUpdating}")
            currentMacroUpdating = null
            startNextMacroUpdate()
        }
    }

    /**
     * Finish data reading and move to Connected state
     */
    private fun finishDataReading() {
        val deviceAddress = getCurrentDeviceAddress() ?: return
        val deviceName = getCurrentDeviceName()
        
        Log.d(TAG, "All data read, moving to Connected state")
        Log.d(TAG, "Layout data: ${cachedLayoutData?.length ?: 0} chars, Keycodes data: ${cachedKeycodesData?.length ?: 0} chars, Macros: ${cachedMacroData.size}")
        
        _connectionState.value = BleConnectionState.Connected(
            deviceAddress = deviceAddress,
            deviceName = deviceName,
            layoutData = cachedLayoutData,
            keycodesData = cachedKeycodesData,
            macroData = cachedMacroData
        )
    }

    // Add callback storage for macro operations
    private var pendingMacroCallback: ((Boolean) -> Unit)? = null
    private var pendingMacroUpdateCallback: ((Boolean) -> Unit)? = null

    /**
     * Clear all state variables related to read, write, and update operations
     * This ensures a clean state for new operations and prevents stale data
     */
    private fun clearAllOperationState() {
        Log.d(TAG, "Clearing all operation state variables")

        // Remove any pending handler callbacks
        handler.removeCallbacksAndMessages(null)

        readRetryCount = 0
        // Clear read operation state
        currentReading = null
        readingByteBuffer.clear()
        // Clear the characteristic read queue
        characteristicReadQueue.clear()

        pendingOffsetWrite = false
        currentOffset = 0

        // Clear cached data
        cachedLayoutData = null
        cachedKeycodesData = null
        cachedMacroData = emptyMap()

        // Clear update operation state
        layoutUpdateData = null
        updateChunks.clear()
        currentUpdateChunkIndex = 0

        // Clear macro operation state
        macroReadingQueue.clear()
        currentMacroReading = null
        macroUpdateData = emptyMap()
        macroUpdateQueue.clear()
        currentMacroUpdating = null

        // Clear bonding state
        isBonding = false

        Log.d(TAG, "All operation state variables cleared")
    }
}
