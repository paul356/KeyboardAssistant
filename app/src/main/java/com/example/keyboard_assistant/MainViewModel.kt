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

    private val _selectedPhysicalLayout = MutableStateFlow<String?>(null)
    val selectedPhysicalLayout = _selectedPhysicalLayout.asStateFlow()

    private val _showDeviceSelectionDialog = MutableStateFlow(false)
    val showDeviceSelectionDialog = _showDeviceSelectionDialog.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning = _isScanning.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<BluetoothDeviceInfo>>(emptyList())
    val discoveredDevices = _discoveredDevices.asStateFlow()

    init {
        // Load saved sync target device
        _syncTargetDevice.value = prefs.getString("syncTargetDevice", null)
        _syncTargetDeviceName.value = prefs.getString("syncTargetDeviceName", null)
        _selectedPhysicalLayout.value = prefs.getString("selectedPhysicalLayout", null)

        // Observe BLE connection state
        viewModelScope.launch {
            bleService.connectionState.collectLatest { state ->
                // Update UI state
                when (state) {
                    is BleConnectionState.Disconnected -> {
                        _keyboardState.value = KeyboardState(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.INIT
                        )
                    }

                    is BleConnectionState.Scanning -> {
                        _isScanning.value = true
                        _discoveredDevices.value = state.devices
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state
                        )
                    }

                    is BleConnectionState.Connecting -> {
                        _isScanning.value = false
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.DiscoveringServices -> {
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.ReadingLayoutData -> {
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.ReadingKeycodeData -> {
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.Connected -> {
                        _isScanning.value = false

                        // Update keyboard state with connected status FIRST
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state
                        )

                        // Process the layout and keycode data
                        if (state.layoutData != null && state.keycodesData != null) {
                            // We have both layout and keycode data, update keyboard layout
                            updateKeyboardLayout(state.layoutData, state.keycodesData)
                        }
                    }

                    is BleConnectionState.UpdatingLayout -> {
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.Error -> {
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

            // Now parse the layout - this returns a KeyboardLayout with keyboardName field
            val layout = KeyboardLayoutParser.parse(
                layoutData,
                keycodesData,
                _totalLayers.value
            )

            // Update parsed keyboard layout
            if (layout != null) {
                // Use the extracted physical layout name if available
                if (layout.keyboardName != null) {
                    _selectedPhysicalLayout.value = layout.keyboardName
                    // Save to preferences
                    prefs.edit().putString("selectedPhysicalLayout", layout.keyboardName).apply()
                    Log.d(TAG, "Using physical layout from JSON: ${layout.keyboardName}")
                }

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

        // Check if the code is actually different (using layer index directly)
        val isCodeDifferent = key.layerCodes[layer] != code

        // Create a new updated key
        val updatedLayerCodes = key.layerCodes.toMutableMap().apply {
            this[layer] = code
        }

        // Only update the display label for the specific layer that was changed
        val updatedDisplayLabels = key.displayLabels.toMutableMap().apply {
            val parts = code.split(" ")
            val displayLabel = if (parts.size > 1) parts.last() else code
            this[layer] = displayLabel
        }

        // Track which layer was modified
        val updatedModifiedLayers = if (isCodeDifferent) {
            key.modifiedLayers + layer
        } else {
            key.modifiedLayers
        }

        val updatedKey = key.copy(
            layerCodes = updatedLayerCodes,
            displayLabels = updatedDisplayLabels,
            isModified = isCodeDifferent,
            modifiedLayers = updatedModifiedLayers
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
        Log.d(TAG, "syncKeyboard() called")
        val targetDevice = _syncTargetDevice.value

        if (targetDevice == null) {
            Log.d(TAG, "No target device set, showing device selection dialog")
            _showDeviceSelectionDialog.value = true
            return
        }

        // Check connection status
        val currentState = _keyboardState.value
        val isConnected = currentState.bleConnectionState is BleConnectionState.Connected

        Log.d(TAG, "Connection status: isConnected=$isConnected, modifiedKeysCount=${currentState.modifiedKeysCount}")
        Log.d(TAG, "Current BLE connection state: ${currentState.bleConnectionState}")
        Log.d(TAG, "BLE connection state type: ${currentState.bleConnectionState::class.simpleName}")

        if (!isConnected) {
            // Not connected, connect first
            Log.d(TAG, "Not connected, attempting to connect to device: $targetDevice")
            connectToDevice(targetDevice)
            return
        }

        // Priority 1: If we have modified keys, upload them immediately (preserves local changes)
        if (currentState.modifiedKeysCount > 0) {
            val layout = currentState.keyboardLayout
            if (layout != null) {
                Log.d(TAG, "Found ${currentState.modifiedKeysCount} modified keys, generating layout JSON...")
                val layoutJson = KeyboardLayoutParser.generateLayoutJson(layout)
                Log.d(TAG, "Generated layout JSON: ${layoutJson.take(200)}...") // Log first 200 chars
                Log.d(TAG, "Sending layout update to device...")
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

        // Parse the new layout from the device - returns KeyboardLayout with keyboardName field
        val newLayout = KeyboardLayoutParser.parse(newLayoutData, currentState.keycodesData, _totalLayers.value) ?: return

        // Update physical layout if provided in the new layout
        if (newLayout.keyboardName != null) {
            _selectedPhysicalLayout.value = newLayout.keyboardName
            // Save to preferences
            prefs.edit().putString("selectedPhysicalLayout", newLayout.keyboardName).apply()
            Log.d(TAG, "Updated physical layout from sync conflict: ${newLayout.keyboardName}")
        }

        // Merge the layouts (taking the higher version and our modified keys)
        val mergedLayout = KeyboardLayoutParser.mergeLayouts(currentLayout, newLayout)

        // Update our layout
        _keyboardState.value = _keyboardState.value.copy(
            keyboardLayout = mergedLayout,
            syncStatus = SyncStatus.ERROR,
            modifiedKeysCount = mergedLayout.keys.count { it.isModified }
        )
    }

    /**
     * Set the selected physical keyboard layout by name
     */
    fun setPhysicalLayout(layoutName: String?) {
        _selectedPhysicalLayout.value = layoutName
        // Save to preferences
        prefs.edit().putString("selectedPhysicalLayout", layoutName).apply()
    }

    /**
     * Add a new physical keyboard layout from JSON string
     *
     * @param json The JSON string containing the keyboard dimensions data
     * @return The name of the added layout, or null if parsing failed
     */
    fun addPhysicalLayoutFromJson(json: String): String? {
        val layoutName = KeyboardDimensionsInitializer.addLayoutFromJson(json)
        if (layoutName != null) {
            // Automatically select the newly added layout
            setPhysicalLayout(layoutName)
        }
        return layoutName
    }

    /**
     * Get all available physical keyboard layouts
     */
    fun getAvailablePhysicalLayouts(): List<String> {
        return KeyboardDimensionsRepository.getAllLayouts().keys.toList()
    }

    override fun onCleared() {
        super.onCleared()
        bleService.disconnect()
    }
}