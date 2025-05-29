package com.example.keyboard_assistant

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val TAG = "MainViewModel"
    private val bleService = BleService(application.applicationContext)
    private val prefs: SharedPreferences = application.getSharedPreferences("KeyboardAssistant", Context.MODE_PRIVATE)

    // All UI state combined in a single object
    private val _keyboardState = MutableStateFlow(KeyboardState())
    val keyboardState = _keyboardState.asStateFlow()

    // Additional UI states that aren't part of the keyboard layout
    private val _currentLayer = MutableStateFlow(0)
    val currentLayer = _currentLayer.asStateFlow()

    private val _totalLayers = MutableStateFlow(3)
    val totalLayers = _totalLayers.asStateFlow()

    private val _keycodesLoaded = MutableStateFlow(false)
    val keycodesLoaded = _keycodesLoaded.asStateFlow()

    private val _selectedKey = MutableStateFlow<KeyboardKey?>(null)
    val selectedKey = _selectedKey.asStateFlow()

    private val _syncTargetDevice = MutableStateFlow<String?>(null)
    val syncTargetDevice = _syncTargetDevice.asStateFlow()

    private val _syncTargetDeviceName = MutableStateFlow<String?>(null)
    val syncTargetDeviceName = _syncTargetDeviceName.asStateFlow()

    private val _showDeviceSelectionDialog = MutableStateFlow(false)
    val showDeviceSelectionDialog = _showDeviceSelectionDialog.asStateFlow()

    // Maintain backward compatibility with existing UI components
    private val _connectionStatus = MutableStateFlow("Disconnected")
    val connectionStatus = _connectionStatus.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning = _isScanning.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<BluetoothDeviceInfo>>(emptyList())
    val discoveredDevices = _discoveredDevices.asStateFlow()

    init {
        // Load saved sync target device
        _syncTargetDevice.value = prefs.getString("syncTargetDevice", null)
        _syncTargetDeviceName.value = prefs.getString("syncTargetDeviceName", null)

        // Observe BLE connection state
        viewModelScope.launch {
            bleService.connectionState.collectLatest { state ->
                // Update UI state
                when (state) {
                    is BleConnectionState.Disconnected -> {
                        _connectionStatus.value = "Disconnected"
                        _keyboardState.value = KeyboardState(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.INIT
                        )
                    }

                    is BleConnectionState.Scanning -> {
                        _connectionStatus.value = "Scanning..."
                        _isScanning.value = true
                        _discoveredDevices.value = state.devices
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state
                        )
                    }

                    is BleConnectionState.Connecting -> {
                        _connectionStatus.value = "Connecting to ${state.deviceName}..."
                        _isScanning.value = false
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.DiscoveringServices -> {
                        _connectionStatus.value = "Discovering services on ${state.deviceName}..."
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.ReadingLayoutData -> {
                        _connectionStatus.value = "Reading layout data from ${state.deviceName}... (${state.bytesRead} bytes)"
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.ReadingKeycodeData -> {
                        _connectionStatus.value = "Reading keycode data from ${state.deviceName}... (${state.bytesRead} bytes)"
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.Connected -> {
                        _connectionStatus.value = "Connected to ${state.deviceName}"
                        _isScanning.value = false

                        // Process the layout and keycode data
                        if (state.layoutData != null && state.keycodesData != null) {
                            // We have both layout and keycode data, update keyboard layout
                            updateKeyboardLayout(state.layoutData, state.keycodesData)
                        }
                    }

                    is BleConnectionState.UpdatingLayout -> {
                        _connectionStatus.value = "Updating layout on ${state.deviceName} (${state.currentChunk}/${state.totalChunks})..."
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.Error -> {
                        _connectionStatus.value = state.message
                        _isScanning.value = false
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.ERROR
                        )
                    }
                }
            }
        }
    }

    /**
     * Update the keyboard layout with raw layout and keycode data
     */
    private fun updateKeyboardLayout(layoutData: String, keycodesData: String) {
        try {
            // Parse keycode data first so it's available for layout parsing
            KeycodeParser.parseKeycodeData(keycodesData)
            _keycodesLoaded.value = KeycodeParser.isInitialized()

            // Now parse the layout
            val layout = KeyboardLayoutParser.parse(
                layoutData,
                keycodesData,
                _totalLayers.value
            )

            // Update parsed keyboard layout
            if (layout != null) {
                _keyboardState.value = _keyboardState.value.copy(
                    keyboardLayout = layout,
                    modifiedKeysCount = layout.keys.count { it.isModified },
                    syncStatus = SyncStatus.SYNCED
                )

                // Update total layers if it's specified in the keycode data
                val parsedLayerCount = KeycodeParser.getLayerCount()
                if (parsedLayerCount > 0 && parsedLayerCount != _totalLayers.value) {
                    _totalLayers.value = parsedLayerCount
                }
            } else {
                _keyboardState.value = _keyboardState.value.copy(syncStatus = SyncStatus.ERROR)
            }
        } catch (e: Exception) {
            _keyboardState.value = _keyboardState.value.copy(syncStatus = SyncStatus.ERROR)
        }
    }

    fun setCurrentLayer(layer: Int) {
        if (layer in 0 until (_totalLayers.value)) {
            _currentLayer.value = layer
        }
    }

    fun setTotalLayers(layers: Int) {
        if (layers > 0) {
            _totalLayers.value = layers

            // Re-parse the layout with the new layer count
            val state = _keyboardState.value.bleConnectionState as? BleConnectionState.Connected
            if (state != null && state.layoutData != null && state.keycodesData != null) {
                updateKeyboardLayout(state.layoutData, state.keycodesData)
            }
        }
    }

    fun selectKey(key: KeyboardKey?) {
        _selectedKey.value = key
    }

    fun updateKeyCode(key: KeyboardKey, layer: Int, code: String) {
        // Get the current keyboard layout
        val layout = _keyboardState.value.keyboardLayout ?: return

        // Convert layer index to layer name
        var layerName = layer.toString()
        if (layer < layout.layerNames.size) {
            layerName = layout.layerNames[layer]
        }

        // Check if the code is actually different
        val isCodeDifferent = key.layerCodes[layerName] != code

        // Create a new updated key
        val updatedLayerCodes = key.layerCodes.toMutableMap().apply {
            this[layerName] = code
        }

        val updatedKey = key.copy(
            layerCodes = updatedLayerCodes,
            displayLabels = updatedLayerCodes.mapValues {
                val parts = it.value.split(" ")
                if (parts.size > 1) parts.last() else it.value
            },
            // Mark as modified only if the code changed
            isModified = isCodeDifferent
        )

        // Update the keyboard layout with the new key
        val updatedKeys = layout.keys.toMutableList().apply {
            val index = indexOfFirst { it.row == key.row && it.column == key.column }
            if (index >= 0) {
                set(index, updatedKey)
            }
        }

        // Create updated keyboard layout
        val updatedLayout = layout.copy(keys = updatedKeys)
        val modifiedKeysCount = updatedKeys.count { it.isModified }

        // Update state
        _keyboardState.value = _keyboardState.value.copy(
            keyboardLayout = updatedLayout,
            modifiedKeysCount = modifiedKeysCount,
            isModified = modifiedKeysCount > 0,
            syncStatus = if (modifiedKeysCount > 0) SyncStatus.NOT_SYNCED else SyncStatus.SYNCED
        )

        // If this was the selected key, update it
        if (_selectedKey.value?.row == key.row && _selectedKey.value?.column == key.column) {
            _selectedKey.value = updatedKey
        }
    }

    fun startScan() {
        bleService.startScan()

        // Auto-stop scan after 5 seconds if not manually stopped (reduced from 10 seconds)
        viewModelScope.launch {
            delay(5000) // 5 seconds
            if (_isScanning.value) {
                stopScan()
            }
        }
    }

    fun stopScan() {
        bleService.stopScan()
    }

    fun connectToDevice(deviceAddress: String) {
        val deviceName = _syncTargetDeviceName.value
        bleService.connectToDevice(deviceAddress, deviceName)
    }

    fun disconnect() {
        bleService.disconnect()
    }

    /**
     * Handle Bluetooth bond state changes from the BroadcastReceiver
     */
    fun handleBondStateChanged(device: BluetoothDevice?, state: Int) {
        device?.let {
            bleService.handleBondStateChanged(it, state)
        }
    }

    /**
     * Show the device selection dialog
     */
    fun showDeviceSelectionDialog() {
        _showDeviceSelectionDialog.value = true
    }

    /**
     * Hide the device selection dialog
     */
    fun hideDeviceSelectionDialog() {
        _showDeviceSelectionDialog.value = false
    }

    /**
     * Set the sync target device and store it in preferences
     */
    fun setSyncTargetDevice(deviceAddress: String, deviceName: String) {
        _syncTargetDevice.value = deviceAddress
        _syncTargetDeviceName.value = deviceName
        prefs.edit()
            .putString("syncTargetDevice", deviceAddress)
            .putString("syncTargetDeviceName", deviceName)
            .apply()
        hideDeviceSelectionDialog()

        // Connect to the device
        connectToDevice(deviceAddress)
    }

    /**
     * Clear the sync target device from preferences
     */
    fun clearSyncTargetDevice() {
        _syncTargetDevice.value = null
        _syncTargetDeviceName.value = null
        prefs.edit()
            .remove("syncTargetDevice")
            .remove("syncTargetDeviceName")
            .apply()
        disconnect()
    }

    /**
     * Sync the keyboard layout with the device
     */
    fun syncKeyboard() {
        val targetDevice = _syncTargetDevice.value

        if (targetDevice == null) {
            _showDeviceSelectionDialog.value = true
            return
        }

        // Check connection status
        val currentState = _keyboardState.value
        val isConnected = currentState.bleConnectionState is BleConnectionState.Connected

        if (!isConnected) {
            // Not connected, connect first
            connectToDevice(targetDevice)
            return
        }

        // Priority 1: If we have modified keys, upload them immediately (preserves local changes)
        if (currentState.modifiedKeysCount > 0) {
            val layout = currentState.keyboardLayout
            if (layout != null) {
                val layoutJson = KeyboardLayoutParser.generateLayoutJson(layout)
                bleService.sendLayoutUpdate(layoutJson)
            }
            return
        }

        // Priority 2: Only download from keyboard if no local layout exists AND no modifications
        if (currentState.keyboardLayout == null) {
            bleService.refreshKeyboardData()
            return
        }

        // If we reach here, we have a layout and no modifications - we're already synced
        _keyboardState.value = currentState.copy(syncStatus = SyncStatus.SYNCED)
    }

    /**
     * Handle sync conflicts
     */
    fun handleSyncConflict(newLayoutData: String) {
        val currentLayout = _keyboardState.value.keyboardLayout ?: return
        val currentState = _keyboardState.value.bleConnectionState as? BleConnectionState.Connected

        // Need both layout and keycode data to merge layouts
        if (currentState?.keycodesData == null) return

        // Parse the new layout from the device
        val newLayout = KeyboardLayoutParser.parse(newLayoutData, currentState.keycodesData, _totalLayers.value) ?: return

        // Merge the layouts (taking the higher version and our modified keys)
        val mergedLayout = KeyboardLayoutParser.mergeLayouts(currentLayout, newLayout)

        // Update our layout
        _keyboardState.value = _keyboardState.value.copy(
            keyboardLayout = mergedLayout,
            syncStatus = SyncStatus.ERROR,
            modifiedKeysCount = mergedLayout.keys.count { it.isModified }
        )
    }

    override fun onCleared() {
        super.onCleared()
        bleService.disconnect()
    }
}