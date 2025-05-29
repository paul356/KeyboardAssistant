package com.example.keyboard_assistant

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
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

    // Layout update state
    private var layoutUpdateData: String? = null
    private var updateChunks = mutableListOf<ByteArray>()
    private var currentUpdateChunkIndex = 0

    // Security and connection flags
    private var isBonding = false
    private var pendingRead: BluetoothGattCharacteristic? = null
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
            is BleConnectionState.UpdatingLayout -> state.deviceName
            else -> "Unknown Device"
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!hasRequiredPermissions()) {
            _connectionState.value = BleConnectionState.Error("Missing permissions")
            return
        }

        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            _connectionState.value = BleConnectionState.Error("Bluetooth disabled")
            return
        }

        _connectionState.value = BleConnectionState.Scanning()

        try {
            bluetoothScanner?.startScan(scanCallback)
        } catch (e: Exception) {
            _connectionState.value = BleConnectionState.Error("Scan error: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!hasRequiredPermissions()) return

        bluetoothScanner?.stopScan(scanCallback)

        val devices = (_connectionState.value as? BleConnectionState.Scanning)?.devices ?: emptyList()
        if (devices.isEmpty()) {
            _connectionState.value = BleConnectionState.Error("No devices found")
        } else {
            _connectionState.value = BleConnectionState.Disconnected
        }
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(deviceAddress: String, deviceName: String? = null) {
        if (!hasRequiredPermissions()) {
            _connectionState.value = BleConnectionState.Error("Missing permissions")
            return
        }

        // Try to find the device in our discovered devices to get the name
        val devices = (_connectionState.value as? BleConnectionState.Scanning)?.devices ?: emptyList()
        val deviceInfo = devices.find { it.address == deviceAddress }
        val finalDeviceName = deviceName ?: deviceInfo?.name ?: "Unknown Device"
        val device = deviceInfo?.device ?: bluetoothAdapter.getRemoteDevice(deviceAddress)

        // Update state to connecting with device name
        _connectionState.value = BleConnectionState.Connecting(deviceAddress, finalDeviceName)

        if (device != null) {
            try {
                // Connect with the appropriate transport method
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                } else {
                    device.connectGatt(context, false, gattCallback)
                }

                // Add a connection timeout - reduced to 5 seconds
                handler.postDelayed({
                    if (_connectionState.value is BleConnectionState.Connecting) {
                        _connectionState.value = BleConnectionState.Error("Connection timeout")

                        // Clean up GATT connection
                        bluetoothGatt?.close()
                        bluetoothGatt = null
                    }
                }, 5000) // 5 second timeout (reduced from 10 seconds)

                // Try to create a bond immediately if not already bonded
                if (device.bondState != BluetoothDevice.BOND_BONDED) {
                    val bondResult = device.createBond()

                    if (bondResult) {
                        isBonding = true

                        // Set a timeout for bonding
                        handler.postDelayed({
                            if (isBonding) {
                                isBonding = false
                            }
                        }, BOND_TIMEOUT_MS)
                    }
                }
            } catch (e: Exception) {
                _connectionState.value = BleConnectionState.Error("Connection error: ${e.message}")
            }
        } else {
            _connectionState.value = BleConnectionState.Error("Device not found")
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        if (!hasRequiredPermissions()) return

        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        // Clear cached data when disconnecting
        Log.d(TAG, "Clearing cached data during disconnect")
        cachedLayoutData = null
        cachedKeycodesData = null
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
            _connectionState.value = BleConnectionState.Error("Scan failed: $errorCode")
        }
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val deviceAddress = gatt.device.address

            if (status == BluetoothGatt.GATT_SUCCESS) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    // Check bond state before proceeding
                    val bondState = gatt.device.bondState

                    if (bondState == BluetoothDevice.BOND_BONDED) {
                        isBonding = false

                        // Request larger MTU to handle larger characteristic values
                        gatt.requestMtu(MAX_MTU_SIZE)

                    } else if (bondState == BluetoothDevice.BOND_BONDING) {
                        isBonding = true
                        // Wait for bonding to complete
                    } else {
                        // Try creating a bond if not already bonded
                        val bondResult = gatt.device.createBond()
                        if (bondResult) {
                            isBonding = true
                        } else {
                            // Proceed without bonding if createBond fails
                            gatt.requestMtu(MAX_MTU_SIZE)
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    _connectionState.value = BleConnectionState.Disconnected
                    isBonding = false
                    pendingRead = null

                    // Clean up resources
                    gatt.close()
                }
            } else {
                gatt.close()
                _connectionState.value = BleConnectionState.Error("Connection error: $status")
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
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

                    // Reset buffers and queues
                    readingByteBuffer.clear()
                    Log.d(TAG, "Cleared readingByteBuffer during service discovery")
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
                    _connectionState.value = BleConnectionState.Error("Target service not found")
                }
            } else {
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

                pendingRead = characteristic

                if (gatt.device.bondState != BluetoothDevice.BOND_BONDED) {
                    gatt.device.createBond()
                    isBonding = true
                }
            } else {
                // Retry logic for failed reads
                if (readRetryCount < MAX_READ_RETRIES) {
                    handler.postDelayed({
                        readRetryCount++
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
            } else {
                // Handle different types of write failures
                if (characteristic.uuid == layoutUpdateUuid) {
                    _connectionState.value = BleConnectionState.Error("Layout update failed")
                } else if (pendingOffsetWrite &&
                         (characteristic.uuid == layoutOffsetUuid || characteristic.uuid == keycodesOffsetUuid)) {
                    pendingOffsetWrite = false
                    currentReading = null
                    startNextRead()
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
            _connectionState.value = BleConnectionState.Error("Missing permissions for read")
            return
        }

        val gatt = bluetoothGatt
        if (gatt == null) {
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
                    _connectionState.value = BleConnectionState.Error("Characteristic not found")
                    currentReading = null
                    startNextRead()
                }
            } else {
                _connectionState.value = BleConnectionState.Error("Service not found")
                currentReading = null
            }
        } else if (characteristicReadQueue.isEmpty() && currentReading == null) {
            // All characteristics have been processed
            // Use our cached data to create the Connected state
            if (cachedLayoutData == null && cachedKeycodesData == null) {
                _connectionState.value = BleConnectionState.Error("Failed to read data")
            } else {
                val deviceName = getCurrentDeviceName()
                _connectionState.value = BleConnectionState.Connected(
                    deviceAddress = deviceAddress,
                    deviceName = deviceName,
                    layoutData = cachedLayoutData,
                    keycodesData = cachedKeycodesData
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun readCharacteristicWithRetry(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        // Set read timeout
        handler.postDelayed({
            if (currentReading == characteristic.uuid) {
                if (readRetryCount < MAX_READ_RETRIES) {
                    readRetryCount++
                    readCharacteristicWithRetry(gatt, characteristic)
                } else {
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
            tryDirectRead(gatt, characteristic)
            return
        }

        val service = gatt.getService(serviceUuid)
        if (service == null) {
            tryDirectRead(gatt, characteristic)
            return
        }

        val offsetChar = service.getCharacteristic(offsetUuid)
        if (offsetChar == null) {
            tryDirectRead(gatt, characteristic)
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
            pendingOffsetWrite = false
            tryDirectRead(gatt, characteristic)
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryDirectRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val result = gatt.readCharacteristic(characteristic)

        if (!result) {
            val bondState = gatt.device.bondState

            if (bondState != BluetoothDevice.BOND_BONDED) {
                // If not bonded, try bonding first
                pendingRead = characteristic
                val bondResult = gatt.device.createBond()
                if (bondResult) {
                    isBonding = true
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
                keycodesData = cachedKeycodesData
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
        Log.d(TAG, "Bond state changed to: $state for device: ${device?.address}")

        if (state == BluetoothDevice.BOND_BONDED) {
            Log.d(TAG, "Device bonded successfully")
            isBonding = false

            // If we had a pending read, retry it
            val gatt = bluetoothGatt
            val characteristic = pendingRead

            if (gatt != null && characteristic != null && device?.address == gatt.device.address) {
                handler.postDelayed({
                    val result = gatt.readCharacteristic(characteristic)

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
