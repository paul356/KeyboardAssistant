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
    private val passwordSelectUuid = UUID.fromString("0000e102-0000-1000-8000-00805f9b34fb") // Backup select by kind/offset/name (write-only)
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
    private var macroUpdatesDeferred = false

    // Security and connection flags
    private var isBonding = false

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
    private val MAX_MTU_SIZE = 512
    private val READ_TIMEOUT_MS = GattSyncTimeouts.CHARACTERISTIC_READ_TIMEOUT_MS
    private val MAX_READ_RETRIES = GattSyncTimeouts.MAX_READ_RETRIES
    private val PASSWORD_BACKUP_IDLE_TIMEOUT_MS = 10000L
    private val PASSWORD_BACKUP_DRAIN_TIMEOUT_MS = 5000L

    private val handler = Handler(Looper.getMainLooper())
    private val timeoutScheduler = GattTimeoutScheduler { delayMs, action ->
        val runnable = Runnable { action() }
        handler.postDelayed(runnable, delayMs)
        GattTimeoutHandle { handler.removeCallbacks(runnable) }
    }
    private val syncWatchdog = GattSyncWatchdog(
        scheduler = timeoutScheduler,
        overallTimeoutMs = GattSyncTimeouts.OVERALL_SYNC_TIMEOUT_MS,
        onFailure = { message -> onSyncAttemptFailed(message) }
    )

    // Bounded sync/update operation state. Each async GATT call stores the
    // watchdog token for the operation it belongs to so a timed-out or stale
    // callback can be ignored safely.
    private val readRetryBudget = GattRetryBudget(GattSyncTimeouts.MAX_READ_RETRIES)
    private var activeConnectionToken: GattSyncWatchdog.OperationToken? = null
    private var activeMtuToken: GattSyncWatchdog.OperationToken? = null
    private var activeDiscoveryToken: GattSyncWatchdog.OperationToken? = null
    private var activeOffsetWriteToken: GattSyncWatchdog.OperationToken? = null
    private var activeReadToken: GattSyncWatchdog.OperationToken? = null
    private var activeLayoutWriteToken: GattSyncWatchdog.OperationToken? = null
    private var activeMacroIdWriteToken: GattSyncWatchdog.OperationToken? = null
    private var activeMacroWriteToken: GattSyncWatchdog.OperationToken? = null
    private val bondTimeoutSlot = GattTimeoutSlot(timeoutScheduler)
    private val connectDelaySlot = GattTimeoutSlot(timeoutScheduler)
    private var pendingBondGatt: BluetoothGatt? = null
    private var gattClosingForSyncFailure: BluetoothGatt? = null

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
            failSync(GattSyncErrors.staleGatt("Missing Bluetooth permissions."))
            return
        }

        // A new connection attempt supersedes any previous sync timers/tokens.
        cancelAllSyncTimers()
        clearSyncOperationState()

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

                    // Set a bounded timeout for bonding; cleared when bonding completes
                    scheduleBondTimeout("Pairing timed out. Please try again.")

                    // Do not initiate connection here - wait for the bond state change receiver
                    // The connection will be initiated in handleBondStateChanged when bonding is successful
                } else {
                    Log.e(TAG, "Failed to initiate bonding process")
                    failSync(GattSyncErrors.staleGatt("Failed to initiate pairing."))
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

                // Set a bounded timeout for bonding
                scheduleBondTimeout("Pairing in progress timed out. Please try again.")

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
                        connectDelaySlot.schedule(2000) {
                            Log.d(TAG, "Retrying connection after BLE-level disconnection")
                            initiateAppLevelConnection(device, deviceAddress, finalDeviceName)
                        }
                    } else {
                        Log.w(TAG, "BLE-level disconnect not available, showing disconnect instructions")
                        failSync(GattSyncErrors.staleGatt("Device is already connected."))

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
                failSync(GattSyncErrors.staleGatt("Unknown bond state."))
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
        connectDelaySlot.cancel()
        if (device == null) {
            Log.e(TAG, "connectToDevice failed: Device not found for address: $deviceAddress")
            failSync(GattSyncErrors.staleGatt("Device not found."))
            return
        }

        bondTimeoutSlot.cancel()
        pendingBondGatt = null
        gattClosingForSyncFailure = null
        val generation = beginSyncAttempt()
        Log.d(TAG, "Initiating GATT connection to ${device.address}")

        val gatt = try {
            // Connect with the appropriate transport method
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, gattCallback)
            }
        } catch (e: Exception) {
            Log.e(TAG, "connectToDevice failed with exception: ${e.message}", e)
            failSync(GattSyncErrors.staleGatt("Connection error: ${e.message ?: "unknown"}."))
            return
        }

        if (gatt == null) {
            Log.e(TAG, "connectGatt returned null for device: $deviceAddress")
            failSync(GattSyncErrors.staleGatt("Connection could not be started."))
            return
        }

        bluetoothGatt = gatt
        activeConnectionToken = syncWatchdog.startOperation(
            generation,
            "Bluetooth connection",
            GattSyncTimeouts.CONNECTION_TIMEOUT_MS
        )
        if (activeConnectionToken == null) {
            Log.e(TAG, "Failed to arm connection timeout for device: $deviceAddress")
            failSync(GattSyncErrors.staleGatt("Connection could not be started."))
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        if (!hasRequiredPermissions()) return

        val gatt = bluetoothGatt
        bluetoothGatt = null
        gattClosingForSyncFailure = null
        cancelAllSyncTimers()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing GATT during disconnect: ${e.message}")
        }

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

            if (gattClosingForSyncFailure === gatt) {
                Log.d(TAG, "Ignoring connection-state callback for GATT closed after sync failure")
                try {
                    gatt.close()
                } catch (e: Exception) {
                    Log.w(TAG, "Error closing failed GATT: ${e.message}")
                }
                return
            }

            val currentGatt = bluetoothGatt
            if (currentGatt == null) {
                // The app already released this connection (disconnect/timeout).
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    try {
                        gatt.close()
                    } catch (e: Exception) {
                        Log.w(TAG, "Error closing released GATT: ${e.message}")
                    }
                }
                return
            }
            if (currentGatt !== gatt) {
                Log.d(TAG, "Ignoring stale GATT callback for old connection: $deviceAddress")
                try {
                    gatt.close()
                } catch (e: Exception) {
                    Log.w(TAG, "Error closing stale GATT: ${e.message}")
                }
                return
            }

            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Connection state change failed: status=$status, newState=$newState, address=$deviceAddress")
                cancelPendingPasswordOperation("Connection lost", clearInFlight = true)
                failSync(GattSyncErrors.staleGatt("Bluetooth connection failed (status=$status)."))
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.d(TAG, "Device successfully connected: $deviceAddress")
                val connectionToken = activeConnectionToken
                activeConnectionToken = null
                if (connectionToken == null || !syncWatchdog.completeOperation(connectionToken)) {
                    Log.d(TAG, "Ignoring stale connection success callback for $deviceAddress")
                    return
                }

                // Check bond state before proceeding
                val bondState = gatt.device.bondState
                Log.d(TAG, "Device bond state: $bondState")

                when (bondState) {
                    BluetoothDevice.BOND_BONDED -> {
                        Log.d(TAG, "Device is bonded, proceeding with MTU request")
                        isBonding = false
                        bondTimeoutSlot.cancel()
                        pendingBondGatt = null
                        requestMtuAndAwait(gatt)
                    }

                    BluetoothDevice.BOND_BONDING -> {
                        Log.d(TAG, "Device is currently bonding, waiting...")
                        isBonding = true
                        pendingBondGatt = gatt
                        scheduleBondTimeout("Pairing in progress timed out. Please try again.")
                    }

                    else -> {
                        Log.d(TAG, "Device not bonded, attempting to create bond")
                        val bondResult = gatt.device.createBond()
                        if (bondResult) {
                            Log.d(TAG, "Bond creation initiated")
                            isBonding = true
                            pendingBondGatt = gatt
                            scheduleBondTimeout("Pairing timed out. Please try again.")
                        } else {
                            Log.w(TAG, "Bond creation failed, proceeding without bonding")
                            requestMtuAndAwait(gatt)
                        }
                    }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.d(TAG, "Device disconnected: $deviceAddress")
                val syncWasActive = syncWatchdog.isActive
                cancelPendingPasswordOperation("Connection lost", clearInFlight = true)
                negotiatedMtu = PasswordAdminMtu.MIN_MTU
                cancelAllSyncTimers()
                clearSyncOperationState()
                isBonding = false
                pendingBondGatt = null
                gattClosingForSyncFailure = gatt
                bluetoothGatt = null
                val disconnectError = GattSyncErrors.syncDisconnectErrorIfActive(syncWasActive)
                _connectionState.value = if (disconnectError != null) {
                    BleConnectionState.Error(disconnectError)
                } else {
                    BleConnectionState.Disconnected
                }

                // Clean up resources
                try {
                    gatt.close()
                } catch (e: Exception) {
                    Log.w(TAG, "Error closing disconnected GATT: ${e.message}")
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (!isCurrentGatt(gatt)) {
                Log.d(TAG, "Ignoring stale onMtuChanged callback")
                return
            }
            val token = activeMtuToken
            activeMtuToken = null
            if (token == null || !syncWatchdog.completeOperation(token)) {
                Log.d(TAG, "Ignoring timed-out onMtuChanged callback")
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "MTU change failed: status=$status")
                negotiatedMtu = PasswordAdminMtu.MIN_MTU
                failSync(GattSyncErrors.staleGatt("Bluetooth MTU negotiation failed (status=$status)."))
                return
            }
            negotiatedMtu = mtu

            val deviceAddress = gatt.device.address
            val deviceName = getCurrentDeviceName()
            _connectionState.value = BleConnectionState.DiscoveringServices(deviceAddress, deviceName)

            // Discover services after MTU is negotiated
            startServiceDiscovery(gatt)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val deviceAddress = gatt.device.address
            if (!isCurrentGatt(gatt)) {
                Log.d(TAG, "Ignoring stale onServicesDiscovered callback")
                return
            }
            val token = activeDiscoveryToken
            activeDiscoveryToken = null
            if (token == null || !syncWatchdog.completeOperation(token)) {
                Log.d(TAG, "Ignoring timed-out onServicesDiscovered callback")
                return
            }

            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Service discovery failed: status=$status")
                failSync(GattSyncErrors.staleGatt("GATT service discovery failed (status=$status)."))
                return
            }

            bluetoothGatt = gatt

            // Look specifically for our target service
            val targetService = gatt.getService(serviceUuid)
            if (targetService == null) {
                Log.e(TAG, "Target service not found. Available services: ${gatt.services.map { it.uuid }}")
                failSync(GattSyncErrors.missingService())
                return
            }

            // Layout/macro reads take priority over any password backup read.
            cancelPendingPasswordOperation("Keyboard sync started", clearInFlight = true)

            val pendingLayoutUpdate = layoutUpdateData != null
            val pendingMacroUpdates = macroUpdateData.isNotEmpty()
            val requiredCharacteristics = GattSyncRequirements.requiredCharacteristics(
                layoutUuid = layoutUuid,
                layoutOffsetUuid = layoutOffsetUuid,
                keycodesUuid = keycodesUuid,
                keycodesOffsetUuid = keycodesOffsetUuid,
                macroCharUuid = macroCharUuid,
                macroOffsetUuid = macroOffsetUuid,
                layoutUpdateUuid = layoutUpdateUuid,
                macroIdUuid = macroIdUuid,
                macroUpdateUuid = macroUpdateUuid,
                pendingLayoutUpdate = pendingLayoutUpdate,
                pendingMacroUpdates = pendingMacroUpdates
            )
            val missing = requiredCharacteristics.firstOrNull {
                targetService.getCharacteristic(it.second) == null
            }
            if (missing != null) {
                Log.e(TAG, "Missing required characteristic ${missing.first} (${missing.second}) after service discovery")
                failSync(GattSyncErrors.missingCharacteristic("${missing.first} (${missing.second})"))
                return
            }

            // Reset buffers and queues
            readingByteBuffer.clear()
            Log.d(TAG, "Cleared readingByteBuffer during service discovery")
            characteristicReadQueue.clear()
            currentReading = null
            pendingOffsetWrite = false
            currentOffset = 0
            readRetryBudget.reset()
            activeReadToken = null
            activeOffsetWriteToken = null
            activeLayoutWriteToken = null
            activeMacroIdWriteToken = null
            activeMacroWriteToken = null

            val layoutUpdateCharacteristic = targetService.getCharacteristic(layoutUpdateUuid)

            // If we have pending layout updates, process them
            if (pendingLayoutUpdate && layoutUpdateCharacteristic != null) {
                // Clear any characteristic reading state before starting layout update
                characteristicReadQueue.clear()
                currentReading = null
                macroUpdatesDeferred = pendingMacroUpdates
                sendLayoutUpdateChunks(gatt, layoutUpdateCharacteristic)
            }
            // If we have pending macro updates, process them
            else if (pendingMacroUpdates) {
                // Clear read state before starting macro updates
                characteristicReadQueue.clear()
                currentReading = null
                macroUpdateQueue.clear()
                macroUpdateQueue.addAll(macroUpdateData.keys)
                startNextMacroUpdate()
            } else {
                // Otherwise start normal characteristic read
                characteristicReadQueue.add(layoutUuid)
                characteristicReadQueue.add(keycodesUuid)
                characteristicReadQueue.add(macroCharUuid)
                startNextRead()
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
            if (!isCurrentGatt(gatt)) {
                Log.d(TAG, "Ignoring stale characteristic read callback after failure")
                return
            }
            if (currentReading != characteristic.uuid) {
                Log.d(TAG, "Ignoring unexpected characteristic read callback: ${characteristic.uuid}")
                return
            }
            val token = activeReadToken
            activeReadToken = null
            if (token == null || !syncWatchdog.completeOperation(token)) {
                Log.d(TAG, "Ignoring timed-out/stale characteristic read callback: ${characteristic.uuid}")
                return
            }

            if (status == BluetoothGatt.GATT_SUCCESS) {
                // Get data using the modern API (using read operation result from callback)
                // If value is null, we need to read it directly from the GATT operation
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
                finalizeCharacteristicRead(characteristic, data)
            } else if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                       status == 0x85 /* GATT_INSUFFICIENT_ENCRYPTION */ ||
                       status == 0x86 /* Bonding required */) {

                Log.w(TAG, "Characteristic read requires authentication/encryption/bonding. Status: $status")
                Log.e(TAG, "Device is not properly bonded. Cannot read characteristic ${characteristic.uuid}")
                failSync(GattSyncErrors.pairingRequired("Reading ${characteristicLabel(characteristic.uuid)}", status))
            } else {
                Log.e(TAG, "Characteristic read failed. UUID: ${characteristic.uuid}, status: $status")
                retryOrFailRead(gatt, characteristic, "GATT read failed (status=$status)")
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
            if (!isCurrentGatt(gatt)) {
                Log.d(TAG, "Ignoring stale characteristic write callback after failure: ${characteristic.uuid}")
                return
            }

            val uuid = characteristic.uuid
            when {
                uuid == layoutUpdateUuid && activeLayoutWriteToken != null -> {
                    val token = activeLayoutWriteToken
                    activeLayoutWriteToken = null
                    if (token == null || !syncWatchdog.completeOperation(token)) {
                        Log.d(TAG, "Ignoring timed-out layout update write callback")
                        return
                    }
                    handleLayoutUpdateWriteResult(gatt, characteristic, status)
                }

                pendingOffsetWrite &&
                    (uuid == layoutOffsetUuid || uuid == keycodesOffsetUuid || uuid == macroOffsetUuid) -> {
                    val token = activeOffsetWriteToken
                    activeOffsetWriteToken = null
                    if (token == null || !syncWatchdog.completeOperation(token)) {
                        Log.d(TAG, "Ignoring timed-out offset write callback: $uuid")
                        return
                    }
                    handleOffsetWriteResult(gatt, uuid, status)
                }

                uuid == macroIdUuid && activeMacroIdWriteToken != null -> {
                    val token = activeMacroIdWriteToken
                    activeMacroIdWriteToken = null
                    if (token == null || !syncWatchdog.completeOperation(token)) {
                        Log.d(TAG, "Ignoring timed-out macro ID write callback")
                        return
                    }
                    handleMacroIdWriteResult(gatt, status)
                }

                uuid == macroUpdateUuid && activeMacroWriteToken != null -> {
                    val token = activeMacroWriteToken
                    activeMacroWriteToken = null
                    if (token == null || !syncWatchdog.completeOperation(token)) {
                        Log.d(TAG, "Ignoring timed-out macro content write callback")
                        return
                    }
                    handleMacroContentWriteResult(gatt, status)
                }

                else -> Log.d(TAG, "Ignoring unexpected/stale characteristic write callback: $uuid")
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            // Sync and password paths do not issue descriptor writes; ignore any stale callback.
            Log.d(TAG, "Ignoring descriptor write callback: ${descriptor.uuid}, status=$status")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startNextRead() {
        if (isBonding) {
            return
        }
        if (!syncWatchdog.isActive) {
            Log.d(TAG, "startNextRead ignored: no active sync attempt")
            return
        }

        if (!hasRequiredPermissions()) {
            Log.e(TAG, "startNextRead failed: Missing required permissions")
            failSync(GattSyncErrors.staleGatt("Missing Bluetooth permissions for read."))
            return
        }

        val gatt = bluetoothGatt
        if (gatt == null) {
            Log.e(TAG, "startNextRead failed: BluetoothGatt is null")
            failSync(GattSyncErrors.staleGatt("Bluetooth connection was lost."))
            return
        }

        val deviceAddress = gatt.device.address
        val deviceName = getCurrentDeviceName()

        if (currentReading == null && characteristicReadQueue.isNotEmpty()) {
            val nextUuid = characteristicReadQueue.poll()
            currentReading = nextUuid
            readRetryBudget.reset()
            currentOffset = 0
            readingByteBuffer.clear()
            Log.d(TAG, "Cleared readingByteBuffer in startNextRead for ${nextUuid}")

            val service = gatt.getService(serviceUuid)
            if (service == null) {
                Log.e(TAG, "Service not found for UUID: $serviceUuid")
                failSync(GattSyncErrors.missingService())
                return
            }
            val characteristic = service.getCharacteristic(nextUuid)
            if (characteristic == null) {
                Log.e(TAG, "Characteristic not found for UUID: $nextUuid")
                failSync(GattSyncErrors.missingCharacteristic("${characteristicLabel(nextUuid)} ($nextUuid)"))
                return
            }

            // Update state based on which characteristic we're reading
            if (nextUuid == layoutUuid) {
                _connectionState.value = BleConnectionState.ReadingLayoutData(deviceAddress, deviceName, 0)
            } else if (nextUuid == keycodesUuid) {
                _connectionState.value = BleConnectionState.ReadingKeycodeData(deviceAddress, deviceName, 0)
            } else if (nextUuid == macroCharUuid) {
                _connectionState.value = BleConnectionState.ReadingMacroData(deviceAddress, deviceName, 0)
            }

            readCharacteristicWithRetry(gatt, characteristic)
        } else if (characteristicReadQueue.isEmpty() && currentReading == null) {
            finishReadingAllCharacteristics(gatt)
        }
    }

    private fun finishReadingAllCharacteristics(gatt: BluetoothGatt) {
        if (cachedLayoutData == null && cachedKeycodesData == null) {
            Log.e(TAG, "Failed to read any data from device")
            failSync(GattSyncErrors.staleGatt("Failed to read required keyboard data."))
            return
        }
        Log.d(TAG, "All characteristics read, moving to Connected state")
        Log.d(TAG, "Layout data: ${cachedLayoutData?.length ?: 0} chars, Keycodes data: ${cachedKeycodesData?.length ?: 0} chars, Macros: ${cachedMacroData.size}")
        _connectionState.value = BleConnectionState.Connected(
            deviceAddress = gatt.device.address,
            deviceName = getCurrentDeviceName(),
            layoutData = cachedLayoutData,
            keycodesData = cachedKeycodesData,
            macroData = cachedMacroData
        )
        if (macroUpdatesDeferred && macroUpdateData.isNotEmpty()) {
            macroUpdatesDeferred = false
            macroUpdateQueue.clear()
            macroUpdateQueue.addAll(macroUpdateData.keys)
            startNextMacroUpdate()
        } else {
            completeSyncSuccessIfIdle()
        }
    }

    @SuppressLint("MissingPermission")
    private fun readCharacteristicWithRetry(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (!syncWatchdog.isActive) {
            Log.d(TAG, "Ignoring read attempt: no active sync attempt")
            return
        }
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
            Log.w(TAG, "No offset UUID found for characteristic: ${characteristic.uuid}")
            failSync(GattSyncErrors.missingCharacteristic("${characteristicLabel(characteristic.uuid)} offset"))
            return
        }

        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.w(TAG, "Service not found for characteristic: ${characteristic.uuid}")
            failSync(GattSyncErrors.missingService())
            return
        }

        val offsetChar = service.getCharacteristic(offsetUuid)
        if (offsetChar == null) {
            Log.w(TAG, "Offset characteristic not found for characteristic: ${characteristic.uuid}")
            failSync(GattSyncErrors.missingCharacteristic("${characteristicLabel(offsetUuid)} ($offsetUuid)"))
            return
        }

        // Create a byte array for the offset value (2 bytes, little-endian)
        val offsetBytes = ByteArray(2)
        offsetBytes[0] = (currentOffset and 0xFF).toByte()
        offsetBytes[1] = ((currentOffset shr 8) and 0xFF).toByte()

        val generation = syncWatchdog.currentGeneration()
        val token = syncWatchdog.startOperation(
            generation,
            "Writing offset for ${characteristicLabel(characteristic.uuid)}",
            GattSyncTimeouts.OFFSET_WRITE_TIMEOUT_MS
        ) { timedOutToken ->
            if (activeOffsetWriteToken == timedOutToken) {
                activeOffsetWriteToken = null
            }
            pendingOffsetWrite = false
            if (currentReading == characteristic.uuid) {
                Log.w(TAG, "Offset write timeout for characteristic: ${characteristic.uuid}")
                retryOrFailRead(gatt, characteristic, "offset write timed out")
            }
        }
        if (token == null) {
            Log.d(TAG, "Ignoring offset write: sync attempt is no longer active")
            return
        }
        activeOffsetWriteToken = token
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
            if (activeOffsetWriteToken == token) {
                activeOffsetWriteToken = null
                syncWatchdog.completeOperation(token)
            }
            retryOrFailRead(gatt, characteristic, "offset write could not be started")
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryDirectRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (!syncWatchdog.isActive || currentReading != characteristic.uuid) {
            Log.d(TAG, "Ignoring direct read for stale characteristic: ${characteristic.uuid}")
            return
        }
        val generation = syncWatchdog.currentGeneration()
        val token = syncWatchdog.startOperation(
            generation,
            "Reading ${characteristicLabel(characteristic.uuid)}",
            GattSyncTimeouts.CHARACTERISTIC_READ_TIMEOUT_MS
        ) { timedOutToken ->
            if (activeReadToken == timedOutToken) {
                activeReadToken = null
            }
            if (currentReading == characteristic.uuid) {
                Log.w(TAG, "Read timeout for characteristic: ${characteristic.uuid}")
                retryOrFailRead(gatt, characteristic, "read timed out")
            }
        }
        if (token == null) {
            Log.d(TAG, "Ignoring direct read: sync attempt is no longer active")
            return
        }
        activeReadToken = token
        Log.d(TAG, "Attempting direct read of characteristic: ${characteristic.uuid}")
        val result = gatt.readCharacteristic(characteristic)

        if (!result) {
            Log.w(TAG, "Direct read failed for characteristic: ${characteristic.uuid}")
            if (activeReadToken == token) {
                activeReadToken = null
                syncWatchdog.completeOperation(token)
            }
            val bondState = gatt.device.bondState
            Log.d(TAG, "Device bond state during failed read: $bondState")

            if (bondState != BluetoothDevice.BOND_BONDED) {
                Log.e(TAG, "Device not bonded. Cannot read characteristic ${characteristic.uuid}")
                failSync(
                    GattSyncErrors.pairingRequired(
                        "Direct read of ${characteristicLabel(characteristic.uuid)}",
                        BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                    )
                )
            } else {
                retryOrFailRead(gatt, characteristic, "readCharacteristic returned false")
            }
        } else {
            Log.d(TAG, "Direct read initiated successfully for characteristic: ${characteristic.uuid}")
        }
    }

    private fun retryOrFailRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        reason: String
    ) {
        if (!syncWatchdog.isActive || currentReading != characteristic.uuid) {
            Log.d(TAG, "Ignoring read retry for stale characteristic: ${characteristic.uuid}")
            return
        }
        if (readRetryBudget.consumeRetry()) {
            val attempt = readRetryBudget.used
            Log.w(
                TAG,
                "Retrying ${characteristicLabel(characteristic.uuid)} read ($reason). " +
                    "Attempt $attempt/${GattSyncTimeouts.MAX_READ_RETRIES}"
            )
            val generation = syncWatchdog.currentGeneration()
            val scheduled = syncWatchdog.scheduleAttemptDelay(
                generation,
                GattSyncTimeouts.READ_RETRY_DELAY_MS
            ) {
                if (syncWatchdog.isAttemptActive(generation) &&
                    currentReading == characteristic.uuid &&
                    !pendingOffsetWrite
                ) {
                    val currentGatt = bluetoothGatt
                    if (currentGatt == null) {
                        failSync(GattSyncErrors.staleGatt("Bluetooth connection was lost."))
                    } else {
                        readCharacteristicWithRetry(currentGatt, characteristic)
                    }
                }
            }
            if (!scheduled) {
                Log.d(TAG, "Retry not scheduled: sync attempt is no longer active")
            }
        } else {
            val operation = "Reading ${characteristicLabel(characteristic.uuid)}"
            val message = GattSyncErrors.retriesExhausted(
                operation,
                GattSyncTimeouts.MAX_READ_RETRIES,
                reason
            )
            Log.e(TAG, message)
            failSync(message)
        }
    }

    private fun finalizeCharacteristicRead(characteristic: BluetoothGattCharacteristic, data: ByteArray) {
        val uuid = characteristic.uuid
        val deviceAddress = getCurrentDeviceAddress() ?: return

        // Safety limit - stop reading if we've accumulated more than 4KB of data
        val MAX_ACCUMULATED_SIZE = 4 * 1024

        // Check if we need to continue reading chunks
        val gatt = bluetoothGatt
        if (gatt != null && data.isNotEmpty()) {
            currentOffset += data.size

            // Update reading state
            if (uuid == layoutUuid) {
                _connectionState.value = BleConnectionState.ReadingLayoutData(deviceAddress, getCurrentDeviceName(), readingByteBuffer.size)
            } else if (uuid == keycodesUuid) {
                _connectionState.value = BleConnectionState.ReadingKeycodeData(deviceAddress, getCurrentDeviceName(), readingByteBuffer.size)
            } else if (uuid == macroCharUuid) {
                _connectionState.value = BleConnectionState.ReadingMacroData(deviceAddress, getCurrentDeviceName(), readingByteBuffer.size)
            }

            // Log chunk read progress
            Log.d(TAG, "Read chunk complete for ${uuid}, buffer size: ${readingByteBuffer.size} bytes, valueSize: ${data.size}")

            // Check if we've hit the safety limit
            if (readingByteBuffer.size >= MAX_ACCUMULATED_SIZE) {
                Log.d(TAG, "Hit safety limit (${MAX_ACCUMULATED_SIZE} bytes), finishing read")
                // Continue with finalizing
            } else {
                // Continue reading next chunk with a fresh per-operation watchdog
                Log.d(TAG, "Reading next chunk for ${uuid} at offset ${currentOffset}")
                readCharacteristicWithRetry(gatt, characteristic)
                return
            }
        }

        // Convert accumulated bytes to string
        val dataString = try {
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
            cachedLayoutData = dataString
            Log.d(TAG, "Updated cachedLayoutData: ${dataString.length} characters" +
                 (if (dataString.length > 20) ", starts with: ${dataString.substring(0, 20)}..." else ""))
        } else if (uuid == keycodesUuid) {
            cachedKeycodesData = dataString
            Log.d(TAG, "Updated cachedKeycodesData: ${dataString.length} characters" +
                 (if (dataString.length > 20) ", starts with: ${dataString.substring(0, 20)}..." else ""))
        } else if (uuid == macroCharUuid) {
            // Parse all macros from the JSON response
            parseAllMacrosFromJson(dataString)
        }

        // Reset reading state before moving on
        pendingOffsetWrite = false
        currentReading = null
        currentOffset = 0
        Log.d(TAG, "Finalizing read for ${uuid}, clearing buffer of ${readingByteBuffer.size} bytes")
        readingByteBuffer.clear()

        // Check if we have complete data
        if (characteristicReadQueue.isEmpty()) {
            finishReadingAllCharacteristics(gatt ?: return)
        } else {
            // Continue with next characteristic in queue
            startNextRead()
        }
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
            bondTimeoutSlot.cancel()

            val connectionState = _connectionState.value
            val currentDeviceAddress = getCurrentDeviceAddress()
            val currentDeviceName = getCurrentDeviceName()
            val pendingGatt = pendingBondGatt
            pendingBondGatt = null

            if (pendingGatt != null) {
                // GATT connected while bonding; continue with MTU negotiation now that the bond exists
                Log.d(TAG, "Bond completed after GATT connect, proceeding with MTU request")
                requestMtuAndAwait(pendingGatt)
            } else if (connectionState is BleConnectionState.Connecting &&
                currentDeviceAddress == deviceAddress &&
                bluetoothGatt == null) {
                // This bond completion is for a new connection attempt, proceed with connection
                Log.d(TAG, "Bond completed during connection process, proceeding with GATT connection")
                connectDelaySlot.schedule(1000) {
                    if (_connectionState.value is BleConnectionState.Connecting && bluetoothGatt == null) {
                        initiateAppLevelConnection(device, deviceAddress, currentDeviceName)
                    }
                }
            } else {
                // Continue with normal flow if needed
                if (currentReading != null && syncWatchdog.isActive) {
                    startNextRead()
                }
            }
        } else if (state == BluetoothDevice.BOND_BONDING) {
            // Bonding is in progress
            Log.d(TAG, "Bonding in progress for device: $deviceAddress")
            isBonding = true
            scheduleBondTimeout("Pairing in progress timed out. Please try again.")
        } else if (state == BluetoothDevice.BOND_NONE) {
            Log.e(TAG, "Bonding failed for connected device")
            bondTimeoutSlot.cancel()
            pendingBondGatt = null
            failSync(GattSyncErrors.staleGatt("Pairing failed. Please try again."))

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
            failSync(GattSyncErrors.staleGatt("Device is not connected."))
            return
        }

        // Check if we're connected
        val gatt = bluetoothGatt
        if (gatt == null) {
            Log.e(TAG, "sendLayoutUpdate failed: GATT is null")
            failSync(GattSyncErrors.staleGatt("Device is not connected."))
            return
        }

        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e(TAG, "sendLayoutUpdate failed: Service not found")
            failSync(GattSyncErrors.missingService())
            return
        }

        val layoutUpdateChar = service.getCharacteristic(layoutUpdateUuid)
        if (layoutUpdateChar == null) {
            Log.e(TAG, "sendLayoutUpdate failed: Update characteristic not found")
            failSync(GattSyncErrors.missingCharacteristic("layout update (0xDFF1) ($layoutUpdateUuid)"))
            return
        }

        beginSyncAttempt()
        Log.d(TAG, "Setting layoutUpdateData and preparing chunks...")
        layoutUpdateData = layoutJson

        Log.d(TAG, "All checks passed, preparing update chunks...")
        // Prepare the layout data in chunks for sending
        prepareUpdateChunks(layoutJson)
        if (updateChunks.isEmpty()) {
            Log.e(TAG, "sendLayoutUpdate failed: No update data")
            failSync(GattSyncErrors.operationFailed("Preparing layout update", "no update data"))
            return
        }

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
            failSync(GattSyncErrors.operationFailed("Preparing layout update", "no update data"))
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
        if (!syncWatchdog.isActive) {
            Log.d(TAG, "Ignoring layout update chunk send: no active sync attempt")
            return
        }
        val deviceAddress = gatt.device.address

        if (currentUpdateChunkIndex >= updateChunks.size) {
            Log.w(TAG, "sendNextUpdateChunk called but currentUpdateChunkIndex >= updateChunks.size")
            failSync(GattSyncErrors.operationFailed("Layout update", "chunk index out of range"))
            return
        }

        val chunkIndex = currentUpdateChunkIndex
        val chunk = updateChunks[chunkIndex]
        Log.d(TAG, "Sending chunk ${chunkIndex + 1}/${updateChunks.size} (${chunk.size} bytes)")

        // Update state with current chunk information
        _connectionState.value = BleConnectionState.UpdatingLayout(
            deviceAddress = deviceAddress,
            currentChunk = chunkIndex + 1,
            totalChunks = updateChunks.size
        )

        val generation = syncWatchdog.currentGeneration()
        val token = syncWatchdog.startOperation(
            generation,
            "Writing layout update chunk ${chunkIndex + 1}/${updateChunks.size}",
            GattSyncTimeouts.CHARACTERISTIC_WRITE_TIMEOUT_MS
        )
        if (token == null) {
            Log.d(TAG, "Ignoring layout chunk write: sync attempt is no longer active")
            return
        }
        activeLayoutWriteToken = token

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
            Log.e(TAG, "Failed to write chunk ${chunkIndex + 1}/${updateChunks.size}")
            if (activeLayoutWriteToken == token) {
                activeLayoutWriteToken = null
                syncWatchdog.completeOperation(token)
            }
            failSync(
                GattSyncErrors.operationFailed(
                    "Sending layout update chunk ${chunkIndex + 1}/${updateChunks.size}",
                    "writeCharacteristic could not start"
                )
            )
        } else {
            Log.d(TAG, "Successfully initiated write for chunk ${chunkIndex + 1}/${updateChunks.size}")
        }
    }

    /**
     * Request a fresh read of the keyboard's layout and keycodes data
     */
    fun refreshKeyboardData() {
        Log.d(TAG, "Refreshing keyboard data")
        cancelPendingPasswordOperation("Keyboard sync started")
        beginSyncAttempt()
        // Clear any existing read state
        currentReading = null
        readRetryBudget.reset()
        pendingOffsetWrite = false
        currentOffset = 0
        readingByteBuffer.clear()
        activeReadToken = null
        activeOffsetWriteToken = null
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
            failSync(GattSyncErrors.staleGatt("Device is not connected."))
            return
        }

        if (macroUpdates.isEmpty()) {
            Log.d(TAG, "No macro updates to send")
            return
        }

        ensureSyncAttempt()
        macroUpdateData = macroUpdates
        macroUpdateQueue.clear()
        macroUpdateQueue.addAll(macroUpdates.keys)

        if (layoutUpdateData != null || updateChunks.isNotEmpty() || activeLayoutWriteToken != null) {
            Log.d(TAG, "Layout update in progress; deferring macro updates until it completes")
            macroUpdatesDeferred = true
            return
        }

        macroUpdatesDeferred = false
        Log.d(TAG, "Starting macro updates for ${macroUpdateQueue.size} macros")
        startNextMacroUpdate()
    }

    /**
     * Start updating the next macro in the queue
     */
    @SuppressLint("MissingPermission")
    private fun startNextMacroUpdate() {
        if (!syncWatchdog.isActive) {
            Log.d(TAG, "startNextMacroUpdate ignored: no active sync attempt")
            return
        }
        val gatt = bluetoothGatt
        if (gatt == null) {
            Log.e(TAG, "startNextMacroUpdate failed: BluetoothGatt is null")
            failSync(GattSyncErrors.staleGatt("Bluetooth connection was lost."))
            return
        }

        if (macroUpdateQueue.isEmpty()) {
            Log.d(TAG, "All macro updates completed")
            // Clear update data
            macroUpdateData = emptyMap()
            currentMacroUpdating = null
            completeSyncSuccessIfIdle()
            return
        }

        val macroId = macroUpdateQueue.removeAt(0)
        val macroContent = macroUpdateData[macroId] ?: ""
        currentMacroUpdating = macroId

        Log.d(TAG, "Updating macro $macroId with content: ${macroContent.take(50)}${if (macroContent.length > 50) "..." else ""}")

        // First write the macro ID, then its content once the ID write callback arrives
        writeMacroIdForUpdate(gatt, macroId)
    }

    /**
     * Write macro ID for update operation
     */
    @SuppressLint("MissingPermission")
    private fun writeMacroIdForUpdate(gatt: BluetoothGatt, macroId: Int) {
        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e(TAG, "Service not found for macro ID write")
            failSync(GattSyncErrors.missingService())
            return
        }

        val macroIdChar = service.getCharacteristic(macroIdUuid)
        if (macroIdChar == null) {
            Log.e(TAG, "Macro ID characteristic not found")
            failSync(GattSyncErrors.missingCharacteristic("macro ID (0xE001) ($macroIdUuid)"))
            return
        }

        val macroIdString = "MACRO$macroId"
        val macroIdBytes = macroIdString.toByteArray()

        val generation = syncWatchdog.currentGeneration()
        val token = syncWatchdog.startOperation(
            generation,
            "Writing macro ID $macroId",
            GattSyncTimeouts.CHARACTERISTIC_WRITE_TIMEOUT_MS
        )
        if (token == null) {
            Log.d(TAG, "Ignoring macro ID write: sync attempt is no longer active")
            return
        }
        activeMacroIdWriteToken = token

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
            Log.e(TAG, "Failed to start macro ID write for macro $macroId")
            if (activeMacroIdWriteToken == token) {
                activeMacroIdWriteToken = null
                syncWatchdog.completeOperation(token)
            }
            failSync(
                GattSyncErrors.operationFailed(
                    "Writing macro ID $macroId",
                    "writeCharacteristic could not start"
                )
            )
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
            failSync(GattSyncErrors.missingService())
            return
        }

        val macroUpdateChar = service.getCharacteristic(macroUpdateUuid)
        if (macroUpdateChar == null) {
            Log.e(TAG, "Macro update characteristic not found")
            failSync(GattSyncErrors.missingCharacteristic("macro update (0xE004) ($macroUpdateUuid)"))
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
        val generation = syncWatchdog.currentGeneration()
        val token = syncWatchdog.startOperation(
            generation,
            "Writing macro $macroId content",
            GattSyncTimeouts.CHARACTERISTIC_WRITE_TIMEOUT_MS
        )
        if (token == null) {
            Log.d(TAG, "Ignoring macro content write: sync attempt is no longer active")
            return
        }
        activeMacroWriteToken = token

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
            Log.e(TAG, "Failed to start macro content write for macro $macroId")
            if (activeMacroWriteToken == token) {
                activeMacroWriteToken = null
                syncWatchdog.completeOperation(token)
            }
            failSync(
                GattSyncErrors.operationFailed(
                    "Writing macro $macroId content",
                    "writeCharacteristic could not start"
                )
            )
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
        completeSyncSuccessIfIdle()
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

    // ===== PASSWORD VAULT BACKUP =====

    /**
     * Reads the encrypted password vault backup using E102/E101.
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

    /**
     * Reads the current vault revision via E102/E101 kind 3 (8-byte unsigned
     * little-endian) under the same mutex/timeout/single-in-flight discipline
     * as backup reads. Call only after an initialized vault metadata read.
     */
    suspend fun readPasswordVaultRevision(): VaultRevisionResult {
        return passwordProtocolMutex.withLock {
            synchronized(passwordLock) { passwordOperationCancelled = false }
            PasswordBackupClient(
                transport = GattPasswordBackupTransport(),
                maxRetries = MAX_READ_RETRIES
            ).readVaultRevision()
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

    fun cancelPasswordRestoreOperation() {
        cancelPendingPasswordOperation("Password restore cancelled")
    }

    /**
     * Executes one complete vault restore (BEGIN..COMMIT) on E104/E105 under
     * the shared password mutex, cancel token and single-in-flight GATT
     * ownership. Only the connected/admin-supported preconditions are checked
     * up front; no E101/E102 backup characteristic is used. Every frame is
     * bounded to 168 bytes by the shared MTU check and is never retried.
     */
    suspend fun restorePasswordVault(request: PasswordRestoreRequest): PasswordRestoreOutcome {
        if (_connectionState.value !is BleConnectionState.Connected) {
            return PasswordRestoreOutcome.Failed(
                stage = PasswordRestoreStage.TRANSPORT,
                status = null,
                message = "Keyboard is not connected",
                requiresRefresh = false,
                transportError = true
            )
        }
        if (!isPasswordAdminSupported()) {
            return PasswordRestoreOutcome.Unsupported(
                "Firmware does not support password vault restore"
            )
        }
        return passwordProtocolMutex.withLock {
            synchronized(passwordLock) { passwordOperationCancelled = false }
            PasswordRestoreClient(GattPasswordRestoreTransport()).restore(request)
        }
    }

    private fun isPasswordProtocolReadCharacteristic(uuid: UUID): Boolean {
        return uuid == passwordDataUuid ||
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
    private inner class GattPasswordRestoreTransport : PasswordRestoreTransport {
        private val delegate = GattPasswordAdminTransport()

        override suspend fun writeCommand(frame: ByteArray) {
            try {
                delegate.writeCommand(frame)
            } catch (e: PasswordAdminException) {
                throw e.toRestoreException()
            }
        }

        override suspend fun readResult(): ByteArray {
            return try {
                delegate.readResult()
            } catch (e: PasswordAdminException) {
                throw e.toRestoreException()
            }
        }

        private fun PasswordAdminException.toRestoreException(): PasswordRestoreException {
            return when (this) {
                is PasswordAdminException.Unsupported -> PasswordRestoreException.Unsupported(
                    message ?: "Firmware does not support password vault restore"
                )
                is PasswordAdminException.Disconnected -> PasswordRestoreException.Disconnected(
                    message ?: "Keyboard is not connected"
                )
                is PasswordAdminException.MtuTooSmall -> PasswordRestoreException.MtuTooSmall(
                    message ?: "Bluetooth MTU is too small for password restore"
                )
                is PasswordAdminException.Timeout -> PasswordRestoreException.Timeout(
                    message ?: "Password restore timed out"
                )
                is PasswordAdminException.TransportFailure ->
                    PasswordRestoreException.TransportFailure(
                        message = message ?: "Bluetooth operation failed",
                        status = status
                    )
                is PasswordAdminException.Cancelled -> PasswordRestoreException.Cancelled(
                    message ?: "Password restore cancelled"
                )
            }
        }
    }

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
        override suspend fun writeSelect(kind: Int, offset: Int, name: String?) {
            val payload = PasswordBackupSelectCodec.encode(kind, offset, name)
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
        val select = service.getCharacteristic(passwordSelectUuid)
            ?: throw PasswordBackupException.Unsupported()
        val data = service.getCharacteristic(passwordDataUuid)
            ?: throw PasswordBackupException.Unsupported()
        return PasswordBackupCharacteristics(select, data)
    }

    // ===== BOUNDED GATT SYNC/OPERATION HELPERS =====

    private fun beginSyncAttempt(): Long {
        activeConnectionToken = null
        activeMtuToken = null
        activeDiscoveryToken = null
        activeOffsetWriteToken = null
        activeReadToken = null
        activeLayoutWriteToken = null
        activeMacroIdWriteToken = null
        activeMacroWriteToken = null
        macroUpdatesDeferred = false
        val generation = syncWatchdog.beginAttempt()
        Log.d(
            TAG,
            "Started bounded GATT sync attempt generation=$generation " +
                "(overall timeout ${GattSyncTimeouts.OVERALL_SYNC_TIMEOUT_MS} ms)"
        )
        return generation
    }

    private fun ensureSyncAttempt(): Long {
        if (syncWatchdog.isActive) return syncWatchdog.currentGeneration()
        return beginSyncAttempt()
    }

    private fun completeSyncSuccess() {
        val generation = syncWatchdog.currentGeneration()
        if (syncWatchdog.completeSuccess(generation)) {
            Log.d(TAG, "GATT sync attempt generation=$generation completed successfully")
        }
    }

    private fun completeSyncSuccessIfIdle() {
        if (layoutUpdateData != null || updateChunks.isNotEmpty() || activeLayoutWriteToken != null ||
            currentReading != null || characteristicReadQueue.isNotEmpty() || pendingOffsetWrite ||
            activeReadToken != null || activeOffsetWriteToken != null ||
            activeMacroIdWriteToken != null || activeMacroWriteToken != null ||
            macroUpdateData.isNotEmpty() || macroUpdateQueue.isNotEmpty() || currentMacroUpdating != null ||
            macroUpdatesDeferred
        ) {
            return
        }
        completeSyncSuccess()
    }

    private fun isCurrentGatt(gatt: BluetoothGatt): Boolean = bluetoothGatt === gatt

    private fun characteristicLabel(uuid: UUID): String {
        return when (uuid) {
            layoutUuid -> "layout (0xDEF1)"
            layoutOffsetUuid -> "layout offset (0xDEF2)"
            keycodesUuid -> "keycodes (0xDEF3)"
            keycodesOffsetUuid -> "keycodes offset (0xDEF4)"
            layoutUpdateUuid -> "layout update (0xDFF1)"
            macroIdUuid -> "macro ID (0xE001)"
            macroCharUuid -> "macro content (0xE002)"
            macroOffsetUuid -> "macro offset (0xE003)"
            macroUpdateUuid -> "macro update (0xE004)"
            else -> uuid.toString()
        }
    }

    private fun scheduleBondTimeout(message: String) {
        if (bondTimeoutSlot.isScheduled) return
        bondTimeoutSlot.schedule(GattSyncTimeouts.BOND_TIMEOUT_MS) {
            if (isBonding) {
                Log.w(TAG, "Bonding timeout after ${GattSyncTimeouts.BOND_TIMEOUT_MS}ms")
                isBonding = false
                pendingBondGatt = null
                failSync(GattSyncErrors.staleGatt(message))
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestMtuAndAwait(gatt: BluetoothGatt) {
        if (!isCurrentGatt(gatt)) return
        if (!syncWatchdog.isActive) {
            Log.d(TAG, "Ignoring MTU request: no active sync attempt")
            return
        }
        val generation = syncWatchdog.currentGeneration()
        val token = syncWatchdog.startOperation(
            generation,
            "Bluetooth MTU negotiation",
            GattSyncTimeouts.MTU_TIMEOUT_MS
        )
        if (token == null) {
            Log.d(TAG, "Failed to arm MTU timeout: no active sync attempt")
            return
        }
        activeMtuToken = token
        val started = gatt.requestMtu(MAX_MTU_SIZE)
        if (!started) {
            Log.e(TAG, "requestMtu returned false for MTU $MAX_MTU_SIZE")
            if (activeMtuToken == token) {
                activeMtuToken = null
                syncWatchdog.completeOperation(token)
            }
            failSync(GattSyncErrors.operationFailed("Bluetooth MTU negotiation", "requestMtu returned false"))
        }
    }

    @SuppressLint("MissingPermission")
    private fun startServiceDiscovery(gatt: BluetoothGatt) {
        if (!isCurrentGatt(gatt)) return
        if (!syncWatchdog.isActive) {
            Log.d(TAG, "Ignoring service discovery: no active sync attempt")
            return
        }
        val generation = syncWatchdog.currentGeneration()
        val token = syncWatchdog.startOperation(
            generation,
            "GATT service discovery",
            GattSyncTimeouts.DISCOVERY_TIMEOUT_MS
        )
        if (token == null) {
            Log.d(TAG, "Failed to arm service discovery timeout")
            return
        }
        activeDiscoveryToken = token
        val started = gatt.discoverServices()
        if (!started) {
            Log.e(TAG, "discoverServices returned false")
            if (activeDiscoveryToken == token) {
                activeDiscoveryToken = null
                syncWatchdog.completeOperation(token)
            }
            failSync(GattSyncErrors.operationFailed("GATT service discovery", "discoverServices returned false"))
        }
    }

    private fun startCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (!syncWatchdog.isActive || currentReading != characteristic.uuid) {
            Log.d(TAG, "Ignoring read start for stale characteristic: ${characteristic.uuid}")
            return
        }
        val generation = syncWatchdog.currentGeneration()
        val token = syncWatchdog.startOperation(
            generation,
            "Reading ${characteristicLabel(characteristic.uuid)}",
            GattSyncTimeouts.CHARACTERISTIC_READ_TIMEOUT_MS
        ) { timedOutToken ->
            if (activeReadToken == timedOutToken) activeReadToken = null
            if (currentReading == characteristic.uuid) {
                Log.w(TAG, "Read timeout for characteristic: ${characteristic.uuid}")
                retryOrFailRead(gatt, characteristic, "read timed out")
            }
        }
        if (token == null) return
        activeReadToken = token
        val readStarted = gatt.readCharacteristic(characteristic)
        if (!readStarted) {
            Log.w(TAG, "readCharacteristic returned false for ${characteristic.uuid}")
            if (activeReadToken == token) {
                activeReadToken = null
                syncWatchdog.completeOperation(token)
            }
            retryOrFailRead(gatt, characteristic, "readCharacteristic returned false")
        }
    }

    private fun handleOffsetWriteResult(gatt: BluetoothGatt, offsetUuid: UUID, status: Int) {
        pendingOffsetWrite = false
        val dataCharUuid = when (offsetUuid) {
            layoutOffsetUuid -> layoutUuid
            keycodesOffsetUuid -> keycodesUuid
            macroOffsetUuid -> macroCharUuid
            else -> null
        }
        if (dataCharUuid == null) {
            failSync(GattSyncErrors.missingCharacteristic("${characteristicLabel(offsetUuid)} data characteristic"))
            return
        }
        val service = gatt.getService(serviceUuid)
        if (service == null) {
            failSync(GattSyncErrors.missingService())
            return
        }
        val dataChar = service.getCharacteristic(dataCharUuid)
        if (dataChar == null) {
            failSync(GattSyncErrors.missingCharacteristic("${characteristicLabel(dataCharUuid)} ($dataCharUuid)"))
            return
        }
        if (currentReading != dataCharUuid) {
            Log.d(TAG, "Ignoring offset write callback for non-current read: $offsetUuid")
            return
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.e(TAG, "Offset write failed for ${characteristicLabel(dataCharUuid)}: status=$status")
            retryOrFailRead(gatt, dataChar, "offset write failed (status=$status)")
            return
        }
        startCharacteristicRead(gatt, dataChar)
    }

    private fun handleLayoutUpdateWriteResult(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int
    ) {
        val deviceAddress = gatt.device.address
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.e(TAG, "Layout update chunk ${currentUpdateChunkIndex + 1}/${updateChunks.size} write failed: status=$status")
            failSync(GattSyncErrors.operationFailed("Writing layout update chunk", "status=$status"))
            return
        }
        Log.d(TAG, "Layout update chunk ${currentUpdateChunkIndex + 1}/${updateChunks.size} write successful")
        if (currentUpdateChunkIndex < updateChunks.size - 1) {
            currentUpdateChunkIndex++
            Log.d(TAG, "Moving to next chunk: ${currentUpdateChunkIndex + 1}/${updateChunks.size}")
            _connectionState.value = BleConnectionState.UpdatingLayout(
                deviceAddress = deviceAddress,
                deviceName = getCurrentDeviceName(),
                currentChunk = currentUpdateChunkIndex + 1,
                totalChunks = updateChunks.size
            )
            sendNextUpdateChunk(gatt, characteristic)
        } else {
            Log.d(TAG, "All layout update chunks sent successfully!")
            layoutUpdateData = null
            updateChunks.clear()
            currentUpdateChunkIndex = 0
            val generation = syncWatchdog.currentGeneration()
            Log.d(
                TAG,
                "Layout update complete, waiting ${GattSyncTimeouts.LAYOUT_REFRESH_DELAY_MS}ms before refreshing layout data..."
            )
            val scheduled = syncWatchdog.scheduleAttemptDelay(
                generation,
                GattSyncTimeouts.LAYOUT_REFRESH_DELAY_MS
            ) {
                if (!syncWatchdog.isAttemptActive(generation)) return@scheduleAttemptDelay
                Log.d(TAG, "Starting layout data refresh after delay...")
                characteristicReadQueue.clear()
                characteristicReadQueue.add(layoutUuid)
                currentReading = null
                pendingOffsetWrite = false
                readRetryBudget.reset()
                startNextRead()
            }
            if (!scheduled) {
                Log.d(TAG, "Layout refresh delay not scheduled: sync attempt is no longer active")
            }
        }
    }

    private fun handleMacroIdWriteResult(gatt: BluetoothGatt, status: Int) {
        val macroId = currentMacroUpdating
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.e(TAG, "Macro ID write failed for macro $macroId: status=$status")
            failSync(GattSyncErrors.operationFailed("Writing macro ID $macroId", "status=$status"))
            return
        }
        Log.d(TAG, "Macro ID write successful for macro $macroId")
        if (macroId == null) {
            failSync(GattSyncErrors.operationFailed("Writing macro update", "missing macro ID"))
            return
        }
        writeMacroContent(gatt, macroUpdateData[macroId] ?: "")
    }

    private fun handleMacroContentWriteResult(gatt: BluetoothGatt, status: Int) {
        val macroId = currentMacroUpdating
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.e(TAG, "Macro content write failed for macro $macroId: status=$status")
            failSync(GattSyncErrors.operationFailed("Writing macro $macroId content", "status=$status"))
            return
        }
        Log.d(TAG, "Macro content update successful for macro $macroId")
        if (macroId != null && macroUpdateData.containsKey(macroId)) {
            val updatedMacroData = cachedMacroData.toMutableMap()
            updatedMacroData[macroId] = macroUpdateData[macroId]!!
            cachedMacroData = updatedMacroData
        }
        currentMacroUpdating = null
        startNextMacroUpdate()
    }

    private fun failSync(message: String) {
        val fullMessage = if (message.contains(GattSyncErrors.STALE_GATT_HINT)) {
            message
        } else {
            GattSyncErrors.staleGatt(message)
        }
        Log.e(TAG, "GATT sync failure: $fullMessage")
        if (syncWatchdog.failCurrent(fullMessage)) {
            return
        }
        val currentState = _connectionState.value
        if (currentState is BleConnectionState.Error) {
            Log.d(TAG, "Ignoring duplicate sync failure while already in Error")
            return
        }
        onSyncAttemptFailed(fullMessage)
    }

    private fun onSyncAttemptFailed(message: String) {
        Log.e(TAG, "GATT sync attempt failed and cleaned up: $message")
        cancelAllSyncTimers()
        clearSyncOperationState()
        isBonding = false
        pendingBondGatt = null
        val gatt = bluetoothGatt
        if (gatt != null) {
            gattClosingForSyncFailure = gatt
            bluetoothGatt = null
            try {
                gatt.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "Error disconnecting GATT after sync failure: ${e.message}")
            }
            try {
                gatt.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing GATT after sync failure: ${e.message}")
            }
        }
        cancelPendingPasswordOperation("Connection lost", clearInFlight = true)
        negotiatedMtu = PasswordAdminMtu.MIN_MTU
        _connectionState.value = BleConnectionState.Error(message)
    }

    private fun cancelAllSyncTimers() {
        syncWatchdog.cancel()
        bondTimeoutSlot.cancel()
        connectDelaySlot.cancel()
    }

    private fun clearSyncOperationState() {
        activeConnectionToken = null
        activeMtuToken = null
        activeDiscoveryToken = null
        activeOffsetWriteToken = null
        activeReadToken = null
        activeLayoutWriteToken = null
        activeMacroIdWriteToken = null
        activeMacroWriteToken = null
        readRetryBudget.reset()
        currentReading = null
        readingByteBuffer.clear()
        characteristicReadQueue.clear()
        pendingOffsetWrite = false
        currentOffset = 0
        cachedLayoutData = null
        cachedKeycodesData = null
        cachedMacroData = emptyMap()
        layoutUpdateData = null
        updateChunks.clear()
        currentUpdateChunkIndex = 0
        macroUpdateData = emptyMap()
        macroUpdateQueue.clear()
        currentMacroUpdating = null
        macroUpdatesDeferred = false
    }

    private fun isSyncQueueIdle(): Boolean {
        return !syncWatchdog.isActive &&
            currentReading == null &&
            characteristicReadQueue.isEmpty() &&
            !pendingOffsetWrite &&
            activeReadToken == null &&
            activeOffsetWriteToken == null &&
            activeLayoutWriteToken == null &&
            activeMacroIdWriteToken == null &&
            activeMacroWriteToken == null &&
            layoutUpdateData == null &&
            updateChunks.isEmpty() &&
            macroUpdateData.isEmpty() &&
            macroUpdateQueue.isEmpty() &&
            currentMacroUpdating == null &&
            !macroUpdatesDeferred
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

        // Cancel only our scoped timers (never remove unrelated Handler callbacks)
        cancelAllSyncTimers()
        clearSyncOperationState()

        // Clear bonding state
        isBonding = false
        pendingBondGatt = null

        Log.d(TAG, "All operation state variables cleared")
    }
}
