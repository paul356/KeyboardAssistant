// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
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
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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

    // Password vault characteristic UUIDs (same 0x181C service, all optional)
    private val passwordDataUuid = UUID.fromString("0000e101-0000-1000-8000-00805f9b34fb")   // Encrypted backup data (read-only)
    private val passwordSelectUuid = UUID.fromString("0000e102-0000-1000-8000-00805f9b34fb") // Backup select/seek (write-only)
    private val passwordIndexUuid = UUID.fromString("0000e103-0000-1000-8000-00805f9b34fb")  // Backup index bitmask (read-only)
    private val passwordAdminCommandUuid = UUID.fromString("0000e104-0000-1000-8000-00805f9b34fb") // Admin command (write-only, encrypted)
    private val passwordAdminResultUuid = UUID.fromString("0000e105-0000-1000-8000-00805f9b34fb")  // Admin result (read-only, encrypted)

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

    // Macro update state
    private var macroUpdateData: Map<Int, String> = emptyMap() // macroId -> content
    private var macroUpdateQueue = mutableListOf<Int>() // Queue of macro IDs to update
    private var currentMacroUpdating: Int? = null

    // Security and connection flags
    private var isBonding = false
    private var readRetryCount = 0

    // Password vault backup state
    private class PendingPasswordOperation(
        val id: Long,
        val uuid: UUID,
        val isWrite: Boolean,
        val continuation: CancellableContinuation<ByteArray>
    )

    /**
     * Android GATT callbacks do not carry an operation id, only the
     * characteristic and status. An issued operation therefore stays tracked
     * here until its matching callback arrives (or the connection is reset),
     * and no new backup GATT operation may be issued while it is in flight.
     * This prevents a late callback from a timed-out/cancelled attempt from
     * completing a newer attempt on the same characteristic.
     */
    private class InFlightPasswordOperation(
        val id: Long,
        val uuid: UUID,
        val isWrite: Boolean,
        val gatt: BluetoothGatt
    )

    private class PasswordBackupCharacteristics(
        val index: BluetoothGattCharacteristic,
        val select: BluetoothGattCharacteristic,
        val data: BluetoothGattCharacteristic
    )

    private val passwordLock = Any()
    private var pendingPasswordOperation: PendingPasswordOperation? = null
    private var inFlightPasswordOperation: InFlightPasswordOperation? = null
    private var nextPasswordOperationId = 0L
    private var passwordOperationCancelled = false
    private val passwordProtocolMutex = Mutex()
    private var negotiatedMtu = PasswordAdminMtu.MIN_MTU

    // Constants - Optimized for faster response
    private val READ_TIMEOUT_MS = 5000L  // Reduced from 15000ms to 5000ms
    private val MAX_MTU_SIZE = 512
    private val BOND_TIMEOUT_MS = 10000L // Reduced from 20000ms to 10000ms
    private val MAX_READ_RETRIES = 2     // Reduced from 3 to 2
    private val PASSWORD_BACKUP_IDLE_TIMEOUT_MS = 10000L
    private val PASSWORD_BACKUP_DRAIN_TIMEOUT_MS = 5000L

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
                    cancelPendingPasswordOperation("Connection lost", clearInFlight = true)
                    negotiatedMtu = PasswordAdminMtu.MIN_MTU
                    _connectionState.value = BleConnectionState.Disconnected
                    isBonding = false

                    // Clean up resources
                    gatt.close()
                }
            } else {
                Log.e(TAG, "Connection state change failed: status=$status, newState=$newState, address=$deviceAddress")
                cancelPendingPasswordOperation("Connection lost", clearInFlight = true)
                negotiatedMtu = PasswordAdminMtu.MIN_MTU
                gatt.close()
                _connectionState.value = BleConnectionState.Error("Connection error: $status")
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "MTU change failed: status=$status")
                negotiatedMtu = PasswordAdminMtu.MIN_MTU
                _connectionState.value = BleConnectionState.Error("MTU change failed: $status")
                return
            }
            negotiatedMtu = mtu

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
                    // Layout/macro reads take priority over any password backup read.
                    cancelPendingPasswordOperation("Keyboard sync started", clearInFlight = true)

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
                    characteristicReadQueue.add(macroCharUuid)

                    // If we have pending layout updates, process them
                    if (layoutUpdateData != null && layoutUpdateCharacteristic != null) {
                        // Clear any characteristic reading state before starting layout update
                        characteristicReadQueue.clear()
                        currentReading = null
                        sendLayoutUpdateChunks(gatt, layoutUpdateCharacteristic)
                    }
                    // If we have pending macro updates, process them  
                    else if (macroUpdateData.isNotEmpty()) {
                        // Clear read state before starting macro updates
                        characteristicReadQueue.clear()
                        currentReading = null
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

        // Single implementation of onCharacteristicRead callback (legacy API path)
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (isPasswordProtocolReadCharacteristic(characteristic.uuid)) {
                @Suppress("DEPRECATION")
                val value = if (status == BluetoothGatt.GATT_SUCCESS) {
                    characteristic.value ?: ByteArray(0)
                } else {
                    ByteArray(0)
                }
                handlePasswordReadResult(gatt, characteristic, value, status)
                return
            }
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

        // Android 13+ read callback; values are delivered directly instead of on the characteristic
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (isPasswordProtocolReadCharacteristic(characteristic.uuid)) {
                handlePasswordReadResult(gatt, characteristic, value, status)
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharacteristicRead(gatt, characteristic, value, status)
            } else {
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

            if (status != BluetoothGatt.GATT_SUCCESS) {
                // Handle read failures with same error recovery as regular reads
                if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                    status == 0x85 /* GATT_INSUFFICIENT_ENCRYPTION */ ||
                    status == 0x86 /* Bonding required */) {
                    Log.w(TAG, "Read requires authentication/encryption/bonding. Status: $status")
                    Log.e(TAG, "Device is not properly bonded. Cannot read characteristic")
                    // Skip this characteristic and continue with next
                    currentReading = null
                    startNextRead()
                    return
                }
            }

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
                } else if (characteristic.uuid == macroCharUuid) {
                    _connectionState.value = BleConnectionState.ReadingMacroData(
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
            if (isPasswordProtocolWriteCharacteristic(characteristic.uuid)) {
                handlePasswordWriteResult(gatt, characteristic, status)
                return
            }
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
                    (characteristic.uuid == layoutOffsetUuid || characteristic.uuid == keycodesOffsetUuid || characteristic.uuid == macroOffsetUuid)) {

                    pendingOffsetWrite = false

                    // Determine which data characteristic to read based on which offset was written
                    val dataCharUuid = when (characteristic.uuid) {
                        layoutOffsetUuid -> layoutUuid
                        keycodesOffsetUuid -> keycodesUuid
                        macroOffsetUuid -> macroCharUuid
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
                // Check if this was a macro ID write for updating
                else if (characteristic.uuid == macroIdUuid && pendingMacroUpdateCallback != null) {
                    Log.d(TAG, "Macro ID write successful for updating")
                    handler.removeCallbacksAndMessages(null) // Clear timeout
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
                         (characteristic.uuid == layoutOffsetUuid || characteristic.uuid == keycodesOffsetUuid || characteristic.uuid == macroOffsetUuid)) {
                    pendingOffsetWrite = false
                    currentReading = null
                    startNextRead()
                } else if (characteristic.uuid == macroIdUuid) {
                    // Handle macro ID write failures
                    Log.e(TAG, "Macro ID write failed")
                    handler.removeCallbacksAndMessages(null) // Clear any pending timeouts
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
                    } else if (nextUuid == keycodesUuid) {
                        _connectionState.value = BleConnectionState.ReadingKeycodeData(deviceAddress, deviceName, 0)
                    } else if (nextUuid == macroCharUuid) {
                        _connectionState.value = BleConnectionState.ReadingMacroData(deviceAddress, deviceName, 0)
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
            // All characteristics have been processed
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
        val isMacroChar = characteristic.uuid == macroCharUuid

        if (isLayoutChar || isKeycodesChar || isMacroChar) {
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
            macroCharUuid -> macroOffsetUuid
            else -> null
        }

        if (offsetUuid == null) {
            // For layout/keycode/macro characteristics, skip to next characteristic instead of direct read fallback
            Log.w(TAG, "No offset UUID found for characteristic: ${characteristic.uuid}")
            currentReading = null
            startNextRead()
            return
        }

        val service = gatt.getService(serviceUuid)
        if (service == null) {
            // For layout/keycode/macro characteristics, skip to next characteristic instead of direct read fallback
            Log.w(TAG, "Service not found for characteristic: ${characteristic.uuid}")
            currentReading = null
            startNextRead()
            return
        }

        val offsetChar = service.getCharacteristic(offsetUuid)
        if (offsetChar == null) {
            // For layout/keycode/macro characteristics, skip to next characteristic instead of direct read fallback
            Log.w(TAG, "Offset characteristic not found for characteristic: ${characteristic.uuid}")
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
            } else if (uuid == macroCharUuid) {
                _connectionState.value = BleConnectionState.ReadingMacroData(deviceAddress, getCurrentDeviceName(), readingByteBuffer.size)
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
        } else if (uuid == macroCharUuid) {
            // Parse all macros from the JSON response
            parseAllMacrosFromJson(data)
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
        cancelPendingPasswordOperation("Keyboard sync started")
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
        cancelPendingPasswordOperation("Keyboard sync started")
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
        
        // Add macro characteristic to read queue (no need for individual macro IDs)
        characteristicReadQueue.add(macroCharUuid)

        // Start reading
        startNextRead()
    }

    // ===== MACRO OPERATIONS =====

    /**
     * Send macro updates to the keyboard
     */
    @SuppressLint("MissingPermission")
    fun sendMacroUpdates(macroUpdates: Map<Int, String>) {
        Log.d(TAG, "sendMacroUpdates called with ${macroUpdates.size} macros")
        cancelPendingPasswordOperation("Keyboard sync started")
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

        val macroIdString = "MACRO$macroId"
        val macroIdBytes = macroIdString.toByteArray()

        pendingMacroUpdateCallback = callback

        // Add timeout for macro ID write
        handler.postDelayed({
            if (pendingMacroUpdateCallback != null) {
                Log.w(TAG, "Macro update ID write timeout for macro $macroId")
                pendingMacroUpdateCallback = null
                callback(false)
            }
        }, READ_TIMEOUT_MS)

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

        // Format content as JSON: {"MACRO0": "macro_data"}
        val macroId = currentMacroUpdating ?: 0
        val jsonContent = try {
            val jsonObject = org.json.JSONObject()
            val macroKey = "MACRO$macroId"
            jsonObject.put(macroKey, content)
            val jsonString = jsonObject.toString()
            Log.d(TAG, "Formatted macro $macroId as JSON: ${jsonString.take(100)}${if (jsonString.length > 100) "..." else ""}")
            jsonString
        } catch (e: Exception) {
            Log.e(TAG, "Failed to format macro $macroId as JSON: ${e.message}. Using raw content.")
            // Fallback to raw content if JSON formatting fails
            content
        }

        val contentBytes = jsonContent.toByteArray()
        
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

    /**
     * Parse all macros from JSON response containing all macro data
     */
    private fun parseAllMacrosFromJson(jsonData: String) {
        try {
            val jsonObject = org.json.JSONObject(jsonData)
            val macroMap = mutableMapOf<Int, String>()
            
            // Parse all MACRO0 to MACRO31 keys from the JSON
            for (macroId in 0..31) {
                val macroKey = "MACRO$macroId"
                val content = jsonObject.optString(macroKey, "")
                macroMap[macroId] = content
                Log.d(TAG, "Parsed macro $macroId: ${content.take(50)}${if (content.length > 50) "..." else ""}")
            }
            
            cachedMacroData = macroMap
            Log.d(TAG, "Successfully parsed ${macroMap.size} macros from JSON response")
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse macro JSON data: ${e.message}")
            // Fallback: create empty macros to prevent app crashes
            val emptyMacroMap = mutableMapOf<Int, String>()
            for (macroId in 0..31) {
                emptyMacroMap[macroId] = ""
            }
            cachedMacroData = emptyMacroMap
        }
    }

    // Add callback storage for macro update operations
    private var pendingMacroUpdateCallback: ((Boolean) -> Unit)? = null

    // ===== PASSWORD VAULT BACKUP =====

    /**
     * Reads the encrypted password vault backup using E103/E102/E101.
     * Read-only with respect to the vault: only characteristic reads and E102
     * select writes are issued. Never decrypts any blob.
     */
    suspend fun readPasswordVault(): VaultReadResult {
        return passwordProtocolMutex.withLock {
            synchronized(passwordLock) { passwordOperationCancelled = false }
            PasswordBackupClient(
                transport = GattPasswordBackupTransport(),
                maxRetries = MAX_READ_RETRIES
            ).readVault()
        }
    }

    fun cancelPasswordVaultRead() {
        cancelPendingPasswordOperation("Password vault read cancelled")
    }

    fun cancelPasswordAdminOperation() {
        cancelPendingPasswordOperation("Password operation cancelled")
    }

    /**
     * Management characteristics are optional and independent of the backup
     * characteristics: a backup-only firmware keeps list/details/export working
     * while management is reported unsupported.
     */
    fun isPasswordAdminSupported(): Boolean {
        val gatt = bluetoothGatt ?: return false
        if (_connectionState.value !is BleConnectionState.Connected) return false
        val service = gatt.getService(serviceUuid) ?: return false
        return service.getCharacteristic(passwordAdminCommandUuid) != null &&
            service.getCharacteristic(passwordAdminResultUuid) != null
    }

    /**
     * Executes one name-keyed administration command on E104/E105. Shares the
     * protocol mutex and the single in-flight GATT ownership with backup reads
     * so layout/macro operations and password operations never overlap.
     */
    suspend fun executePasswordAdmin(request: PasswordAdminRequest): PasswordAdminOutcome {
        return passwordProtocolMutex.withLock {
            synchronized(passwordLock) { passwordOperationCancelled = false }
            PasswordAdminClient(GattPasswordAdminTransport()).execute(request)
        }
    }

    private fun isPasswordProtocolReadCharacteristic(uuid: UUID): Boolean {
        return uuid == passwordIndexUuid ||
            uuid == passwordDataUuid ||
            uuid == passwordAdminResultUuid
    }

    private fun isPasswordProtocolWriteCharacteristic(uuid: UUID): Boolean {
        return uuid == passwordSelectUuid || uuid == passwordAdminCommandUuid
    }

    /**
     * Cancels the pending continuation. A GATT operation that has already been
     * issued to the stack stays marked in-flight until its callback arrives,
     * because Android callbacks carry no operation id; clearing it early could
     * let a stale callback complete a newer attempt on the same UUID. Only
     * disconnect/connection-reset paths pass [clearInFlight] = true.
     */
    private fun cancelPendingPasswordOperation(message: String, clearInFlight: Boolean = false) {
        val pending = synchronized(passwordLock) {
            passwordOperationCancelled = true
            val op = pendingPasswordOperation
            pendingPasswordOperation = null
            if (clearInFlight) {
                inFlightPasswordOperation = null
            }
            op
        }
        if (pending != null && pending.continuation.isActive) {
            pending.continuation.resumeWithException(PasswordBackupException.Cancelled(message))
        }
    }

    private fun handlePasswordReadResult(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int
    ) {
        val operation = synchronized(passwordLock) {
            val inFlight = inFlightPasswordOperation
            if (inFlight == null ||
                inFlight.isWrite ||
                inFlight.uuid != characteristic.uuid ||
                inFlight.gatt !== gatt
            ) {
                return
            }
            // The sole in-flight read has now drained; a new attempt may start.
            inFlightPasswordOperation = null
            val pending = pendingPasswordOperation
            if (pending != null && pending.id == inFlight.id) {
                pendingPasswordOperation = null
                pending
            } else {
                null
            }
        }
        if (operation == null) {
            // Stale callback after timeout/cancellation: drained only.
            Log.d(TAG, "Drained stale password backup read callback: status=$status")
            return
        }
        val continuation = operation.continuation
        if (!continuation.isActive) return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            continuation.resume(value)
        } else {
            val rejected = status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                status == 0x85 /* GATT_INSUFFICIENT_ENCRYPTION */ ||
                status == 0x86 /* Bonding required */ ||
                status == 0x06 /* GATT_REQUEST_NOT_SUPPORTED */
            Log.w(TAG, "Password backup read failed: status=$status")
            continuation.resumeWithException(
                PasswordBackupException.TransportFailure(
                    message = "GATT read failed (status=$status)",
                    status = status,
                    transient = !rejected
                )
            )
        }
    }

    private fun handlePasswordWriteResult(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int
    ) {
        val operation = synchronized(passwordLock) {
            val inFlight = inFlightPasswordOperation
            if (inFlight == null ||
                !inFlight.isWrite ||
                inFlight.uuid != characteristic.uuid ||
                inFlight.gatt !== gatt
            ) {
                return
            }
            // The sole in-flight write has now drained; a new attempt may start.
            inFlightPasswordOperation = null
            val pending = pendingPasswordOperation
            if (pending != null && pending.id == inFlight.id) {
                pendingPasswordOperation = null
                pending
            } else {
                null
            }
        }
        if (operation == null) {
            // Stale callback after timeout/cancellation: drained only.
            Log.d(TAG, "Drained stale password backup select callback: status=$status")
            return
        }
        val continuation = operation.continuation
        if (!continuation.isActive) return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            continuation.resume(ByteArray(0))
        } else {
            val rejected = status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                status == 0x85 /* GATT_INSUFFICIENT_ENCRYPTION */ ||
                status == 0x86 /* Bonding required */ ||
                status == 0x03 /* GATT_WRITE_NOT_PERMITTED */ ||
                status == 0x06 /* GATT_REQUEST_NOT_SUPPORTED */
            Log.w(TAG, "Password backup select write failed: status=$status")
            continuation.resumeWithException(
                PasswordBackupException.TransportFailure(
                    message = "GATT write failed (status=$status)",
                    status = status,
                    transient = !rejected
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    private inner class GattPasswordAdminTransport : PasswordAdminTransport {
        override suspend fun writeCommand(frame: ByteArray) {
            val gatt = requirePasswordAdminGatt()
            val characteristics = requirePasswordAdminCharacteristics(gatt)
            if (!PasswordAdminMtu.canWrite(frame.size, negotiatedMtu)) {
                throw PasswordAdminException.MtuTooSmall(
                    "Bluetooth MTU $negotiatedMtu is too small for the ${frame.size}-byte " +
                        "password command (needs MTU ${PasswordAdminMtu.requiredMtu(frame.size)})"
                )
            }
            try {
                performPasswordGattOperation(
                    description = "admin command write",
                    characteristicUuid = passwordAdminCommandUuid,
                    isWrite = true
                ) { currentGatt ->
                    writeCharacteristicCompat(currentGatt, characteristics.command, frame)
                }
            } catch (e: PasswordBackupException) {
                throw mapAdminException(e)
            }
        }

        override suspend fun readResult(): ByteArray {
            val gatt = requirePasswordAdminGatt()
            val characteristics = requirePasswordAdminCharacteristics(gatt)
            return try {
                performPasswordGattOperation(
                    description = "admin result read",
                    characteristicUuid = passwordAdminResultUuid,
                    isWrite = false
                ) { currentGatt ->
                    currentGatt.readCharacteristic(characteristics.result)
                }
            } catch (e: PasswordBackupException) {
                throw mapAdminException(e)
            }
        }

        private fun mapAdminException(e: PasswordBackupException): PasswordAdminException {
            return when (e) {
                is PasswordBackupException.Unsupported -> PasswordAdminException.Unsupported()
                is PasswordBackupException.Disconnected -> PasswordAdminException.Disconnected(
                    e.message ?: "Keyboard is not connected"
                )
                is PasswordBackupException.Cancelled -> PasswordAdminException.Cancelled(
                    e.message ?: "Password operation cancelled"
                )
                is PasswordBackupException.Timeout -> PasswordAdminException.Timeout(
                    e.message ?: "Password command timed out"
                )
                is PasswordBackupException.TransportFailure -> PasswordAdminException.TransportFailure(
                    message = e.message ?: "Bluetooth operation failed",
                    status = e.status
                )
                is PasswordBackupException.MalformedData -> PasswordAdminException.TransportFailure(
                    message = e.message ?: "Malformed Bluetooth response"
                )
                is PasswordBackupException.OversizedBlob -> PasswordAdminException.TransportFailure(
                    message = e.message ?: "Bluetooth response too large"
                )
            }
        }
    }

    private class PasswordAdminCharacteristics(
        val command: BluetoothGattCharacteristic,
        val result: BluetoothGattCharacteristic
    )

    private fun requirePasswordAdminGatt(): BluetoothGatt {
        if (!hasRequiredPermissions()) {
            throw PasswordAdminException.TransportFailure(
                message = "Missing Bluetooth permission"
            )
        }
        val gatt = bluetoothGatt ?: throw PasswordAdminException.Disconnected()
        if (_connectionState.value !is BleConnectionState.Connected) {
            throw PasswordAdminException.Disconnected()
        }
        return gatt
    }

    private fun requirePasswordAdminCharacteristics(gatt: BluetoothGatt): PasswordAdminCharacteristics {
        val service = gatt.getService(serviceUuid) ?: throw PasswordAdminException.Unsupported()
        val command = service.getCharacteristic(passwordAdminCommandUuid)
            ?: throw PasswordAdminException.Unsupported()
        val result = service.getCharacteristic(passwordAdminResultUuid)
            ?: throw PasswordAdminException.Unsupported()
        return PasswordAdminCharacteristics(command, result)
    }

    private inner class GattPasswordBackupTransport : PasswordBackupTransport {
        override suspend fun readIndex(): ByteArray {
            val gatt = requirePasswordBackupGatt()
            val characteristics = requirePasswordBackupCharacteristics(gatt)
            return performPasswordGattOperation(
                description = "index read",
                characteristicUuid = passwordIndexUuid,
                isWrite = false
            ) { currentGatt ->
                currentGatt.readCharacteristic(characteristics.index)
            }
        }

        override suspend fun writeSelect(selector: Int, offset: Int) {
            val payload = PasswordBackupSelectCodec.encode(selector, offset)
            val gatt = requirePasswordBackupGatt()
            val characteristics = requirePasswordBackupCharacteristics(gatt)
            performPasswordGattOperation(
                description = "select write",
                characteristicUuid = passwordSelectUuid,
                isWrite = true
            ) { currentGatt ->
                writeCharacteristicCompat(currentGatt, characteristics.select, payload)
            }
        }

        override suspend fun readData(): ByteArray {
            val gatt = requirePasswordBackupGatt()
            val characteristics = requirePasswordBackupCharacteristics(gatt)
            return performPasswordGattOperation(
                description = "data read",
                characteristicUuid = passwordDataUuid,
                isWrite = false
            ) { currentGatt ->
                currentGatt.readCharacteristic(characteristics.data)
            }
        }
    }

    private fun requirePasswordBackupGatt(): BluetoothGatt {
        if (!hasRequiredPermissions()) {
            throw PasswordBackupException.TransportFailure(
                message = "Missing Bluetooth permission",
                transient = false
            )
        }
        val gatt = bluetoothGatt ?: throw PasswordBackupException.Disconnected()
        if (_connectionState.value !is BleConnectionState.Connected) {
            throw PasswordBackupException.Disconnected()
        }
        return gatt
    }

    private fun requirePasswordBackupCharacteristics(gatt: BluetoothGatt): PasswordBackupCharacteristics {
        val service = gatt.getService(serviceUuid)
            ?: throw PasswordBackupException.Unsupported()
        val index = service.getCharacteristic(passwordIndexUuid)
            ?: throw PasswordBackupException.Unsupported()
        val select = service.getCharacteristic(passwordSelectUuid)
            ?: throw PasswordBackupException.Unsupported()
        val data = service.getCharacteristic(passwordDataUuid)
            ?: throw PasswordBackupException.Unsupported()
        return PasswordBackupCharacteristics(index, select, data)
    }

    private fun isSyncQueueIdle(): Boolean {
        return currentReading == null &&
            characteristicReadQueue.isEmpty() &&
            !pendingOffsetWrite &&
            layoutUpdateData == null &&
            updateChunks.isEmpty() &&
            macroUpdateData.isEmpty() &&
            macroUpdateQueue.isEmpty() &&
            currentMacroUpdating == null &&
            pendingMacroUpdateCallback == null
    }

    private suspend fun awaitSyncQueueIdleForPasswordBackup() {
        val deadline = System.currentTimeMillis() + PASSWORD_BACKUP_IDLE_TIMEOUT_MS
        while (!isSyncQueueIdle()) {
            val cancelled = synchronized(passwordLock) { passwordOperationCancelled }
            if (cancelled) throw PasswordBackupException.Cancelled()
            if (_connectionState.value !is BleConnectionState.Connected) {
                throw PasswordBackupException.Disconnected()
            }
            if (System.currentTimeMillis() >= deadline) {
                throw PasswordBackupException.TransportFailure(
                    message = "Keyboard sync is still in progress",
                    transient = false
                )
            }
            delay(100)
        }
    }

    /**
     * Waits for a previously issued backup GATT operation to deliver its
     * callback before a new operation is issued. Bounded, cancellable, and
     * aware of connection loss.
     */
    private suspend fun awaitPasswordInFlightDrain() {
        val deadline = System.currentTimeMillis() + PASSWORD_BACKUP_DRAIN_TIMEOUT_MS
        while (synchronized(passwordLock) { inFlightPasswordOperation != null }) {
            val cancelled = synchronized(passwordLock) { passwordOperationCancelled }
            if (cancelled) throw PasswordBackupException.Cancelled()
            if (_connectionState.value !is BleConnectionState.Connected) {
                throw PasswordBackupException.Disconnected()
            }
            if (System.currentTimeMillis() >= deadline) {
                Log.w(TAG, "Timed out waiting for previous password backup GATT callback")
                throw PasswordBackupException.TransportFailure(
                    message = "Previous Bluetooth backup operation did not complete",
                    transient = false
                )
            }
            delay(50)
        }
    }

    private suspend fun performPasswordGattOperation(
        description: String,
        characteristicUuid: UUID,
        isWrite: Boolean,
        start: (BluetoothGatt) -> Boolean
    ): ByteArray {
        if (synchronized(passwordLock) { passwordOperationCancelled }) {
            throw PasswordBackupException.Cancelled()
        }
        awaitSyncQueueIdleForPasswordBackup()
        if (synchronized(passwordLock) { passwordOperationCancelled }) {
            throw PasswordBackupException.Cancelled()
        }
        // Never issue a new GATT operation while an older one is still in flight;
        // wait for its callback so stale completion is impossible.
        awaitPasswordInFlightDrain()
        if (synchronized(passwordLock) { passwordOperationCancelled }) {
            throw PasswordBackupException.Cancelled()
        }
        val gatt = requirePasswordBackupGatt()
        val result = withTimeoutOrNull(READ_TIMEOUT_MS) {
            suspendCancellableCoroutine<ByteArray> { continuation ->
                var operation: PendingPasswordOperation? = null
                val rejected = synchronized(passwordLock) {
                    if (passwordOperationCancelled) {
                        PasswordBackupException.Cancelled()
                    } else if (pendingPasswordOperation != null || inFlightPasswordOperation != null) {
                        PasswordBackupException.TransportFailure(
                            message = "Another Bluetooth operation is in progress",
                            transient = false
                        )
                    } else {
                        val opId = ++nextPasswordOperationId
                        val op = PendingPasswordOperation(
                            id = opId,
                            uuid = characteristicUuid,
                            isWrite = isWrite,
                            continuation = continuation
                        )
                        pendingPasswordOperation = op
                        inFlightPasswordOperation = InFlightPasswordOperation(
                            id = opId,
                            uuid = characteristicUuid,
                            isWrite = isWrite,
                            gatt = gatt
                        )
                        operation = op
                        null
                    }
                }
                if (rejected != null || operation == null) {
                    continuation.resumeWithException(
                        rejected ?: PasswordBackupException.TransportFailure(
                            message = "Failed to start GATT $description",
                            transient = false
                        )
                    )
                    return@suspendCancellableCoroutine
                }
                val startedOperation = operation!!
                continuation.invokeOnCancellation {
                    synchronized(passwordLock) {
                        if (pendingPasswordOperation?.id == startedOperation.id) {
                            pendingPasswordOperation = null
                        }
                        // Leave inFlightPasswordOperation set: the GATT callback
                        // may still arrive and must be drained before reuse.
                    }
                }
                val canStart = synchronized(passwordLock) {
                    pendingPasswordOperation?.id == startedOperation.id && !passwordOperationCancelled
                }
                if (!canStart) {
                    // Cancelled/timed out before the GATT operation was issued:
                    // no callback will follow, so release the in-flight marker.
                    synchronized(passwordLock) {
                        if (pendingPasswordOperation?.id == startedOperation.id) {
                            pendingPasswordOperation = null
                        }
                        if (inFlightPasswordOperation?.id == startedOperation.id) {
                            inFlightPasswordOperation = null
                        }
                    }
                    if (continuation.isActive) {
                        continuation.resumeWithException(PasswordBackupException.Cancelled())
                    }
                    return@suspendCancellableCoroutine
                }
                val started = try {
                    start(gatt)
                } catch (e: Exception) {
                    Log.e(TAG, "Password backup $description start failed: ${e.javaClass.simpleName}")
                    false
                }
                if (!started) {
                    val removed = synchronized(passwordLock) {
                        val pendingMatches = pendingPasswordOperation?.id == startedOperation.id
                        if (pendingMatches) {
                            pendingPasswordOperation = null
                        }
                        val inFlightMatches = inFlightPasswordOperation?.id == startedOperation.id
                        if (inFlightMatches) {
                            inFlightPasswordOperation = null
                        }
                        pendingMatches || inFlightMatches
                    }
                    if (removed && continuation.isActive) {
                        continuation.resumeWithException(
                            PasswordBackupException.TransportFailure(
                                message = "Failed to start GATT $description",
                                transient = true
                            )
                        )
                    }
                }
            }
        }
        return result ?: throw PasswordBackupException.Timeout("GATT $description timed out")
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                value,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == 0
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    /**
     * Clear all state variables related to read, write, and update operations
     * This ensures a clean state for new operations and prevents stale data
     */
    private fun clearAllOperationState() {
        Log.d(TAG, "Clearing all operation state variables")

        cancelPendingPasswordOperation("Disconnected", clearInFlight = true)
        negotiatedMtu = PasswordAdminMtu.MIN_MTU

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

        // Clear macro update state
        macroUpdateData = emptyMap()
        macroUpdateQueue.clear()
        currentMacroUpdating = null
        
        // Clear macro callbacks to prevent stale callback execution
        pendingMacroUpdateCallback = null

        // Clear bonding state
        isBonding = false

        Log.d(TAG, "All operation state variables cleared")
    }
}
