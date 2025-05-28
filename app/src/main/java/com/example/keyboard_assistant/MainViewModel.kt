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
    
    // UI state for raw layout data
    private val _layoutData = MutableStateFlow<String?>(null)
    val layoutData = _layoutData.asStateFlow()
    
    // UI state for raw keycodes data
    private val _keycodesData = MutableStateFlow<String?>(null)
    val keycodesData = _keycodesData.asStateFlow()
    
    // Parsed keyboard layout
    private val _keyboardLayout = MutableStateFlow<KeyboardLayout?>(null)
    val keyboardLayout = _keyboardLayout.asStateFlow()
    
    // Currently selected layer for display
    private val _currentLayer = MutableStateFlow(0)
    val currentLayer = _currentLayer.asStateFlow()
    
    // Total number of layers available
    private val _totalLayers = MutableStateFlow(3)
    val totalLayers = _totalLayers.asStateFlow()
    
    // Connection status
    private val _connectionStatus = MutableStateFlow("Disconnected")
    val connectionStatus = _connectionStatus.asStateFlow()
    
    // Scanning status
    private val _isScanning = MutableStateFlow(false)
    val isScanning = _isScanning.asStateFlow()
    
    // Discovered devices
    private val _discoveredDevices = MutableStateFlow<List<BluetoothDeviceInfo>>(emptyList())
    val discoveredDevices = _discoveredDevices.asStateFlow()
    
    // Selected key for editing
    private val _selectedKey = MutableStateFlow<KeyboardKey?>(null)
    val selectedKey = _selectedKey.asStateFlow()
    
    // Sync target device address
    private val _syncTargetDevice = MutableStateFlow<String?>(null)
    val syncTargetDevice = _syncTargetDevice.asStateFlow()
    
    // Show device selection dialog
    private val _showDeviceSelectionDialog = MutableStateFlow(false)
    val showDeviceSelectionDialog = _showDeviceSelectionDialog.asStateFlow()
    
    // Current sync status
    private val _syncStatus = MutableStateFlow(SyncStatus.INIT)
    val syncStatus = _syncStatus.asStateFlow()
    
    // Modified keys count (for UI indication)
    private val _modifiedKeysCount = MutableStateFlow(0)
    val modifiedKeysCount = _modifiedKeysCount.asStateFlow()
    
    init {
        // Load saved sync target device
        _syncTargetDevice.value = prefs.getString("syncTargetDevice", null)
        
        viewModelScope.launch {
            bleService.layoutData.collectLatest { layoutValue ->
                _layoutData.value = layoutValue
                updateKeyboardLayout()
            }
        }
        
        viewModelScope.launch {
            bleService.keycodesData.collectLatest { keycodesValue ->
                _keycodesData.value = keycodesValue
                updateKeyboardLayout()
            }
        }
        
        viewModelScope.launch {
            bleService.connectionStatus.collectLatest { status ->
                _connectionStatus.value = status
                
                // Update sync status based on connection status
                if (status == "Connected") {
                    if (_keyboardLayout.value != null) {
                        _syncStatus.value = SyncStatus.SYNCED
                    } else {
                        // Connected but no data yet
                        _syncStatus.value = SyncStatus.SYNCING
                    }
                } else if (status == "Connection failed" || status == "Disconnected") {
                    _syncStatus.value = SyncStatus.ERROR
                }
            }
        }
        
        // Add collector for sync update status changes
        viewModelScope.launch {
            bleService.syncUpdateStatus.collectLatest { status ->
                Log.d(TAG, "Received sync update status: $status")
                when (status) {
                    "SUCCESS" -> {
                        Log.d(TAG, "Setting sync status to SYNCED based on SUCCESS from BleService")
                        _syncStatus.value = SyncStatus.SYNCED
                    }
                    "ERROR" -> {
                        Log.d(TAG, "Setting sync status to ERROR based on ERROR from BleService")
                        _syncStatus.value = SyncStatus.ERROR
                    }
                    "VERSION_CONFLICT" -> {
                        Log.d(TAG, "Setting sync status to ERROR based on VERSION_CONFLICT from BleService")
                        // Handle version conflict, but we'll still need to get the new layout
                        _syncStatus.value = SyncStatus.ERROR
                    }
                    "NOT_CONNECTED" -> {
                        Log.d(TAG, "Setting sync status to INIT based on NOT_CONNECTED from BleService")
                        // We are in the initial not connected state
                        _syncStatus.value = SyncStatus.INIT
                    }
                    null -> {
                        Log.d(TAG, "Ignoring null sync update status from BleService")
                        // Ignore null status, it's just the initial state
                    }
                }
            }
        }
        
        viewModelScope.launch {
            bleService.isScanning.collectLatest { scanning ->
                _isScanning.value = scanning
            }
        }
        
        viewModelScope.launch {
            bleService.discoveredDevices.collectLatest { devices ->
                _discoveredDevices.value = devices
            }
        }
    }
    
    private fun updateKeyboardLayout() {
        val layout = KeyboardLayoutParser.parse(
            _layoutData.value, 
            _keycodesData.value,
            _totalLayers.value
        )
        
        // Check if we're receiving layout data for the first time
        val isFirstLayout = _keyboardLayout.value == null && layout != null
        
        _keyboardLayout.value = layout
        
        // Count modified keys
        _modifiedKeysCount.value = layout?.keys?.count { it.isModified } ?: 0
        
        // Update sync status based on layout availability
        if (isFirstLayout) {
            // When we first download the layout from the keyboard, set status to NOT_SYNCED
            Log.d(TAG, "First layout data received, updating sync status from ${_syncStatus.value} to NOT_SYNCED")
            if (_syncStatus.value == SyncStatus.INIT || _syncStatus.value == SyncStatus.SYNCING) {
                _syncStatus.value = SyncStatus.NOT_SYNCED
            }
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
            updateKeyboardLayout()
        }
    }
    
    fun selectKey(key: KeyboardKey?) {
        _selectedKey.value = key
    }
    
    fun updateKeyCode(key: KeyboardKey, layer: Int, code: String) {
        // Convert layer index to layer name
        var layerName = layer.toString()
        // Try to get the actual layer name from the layout
        _keyboardLayout.value?.let { layout ->
            if (layer < layout.layerNames.size) {
                layerName = layout.layerNames[layer]
            }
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
        _keyboardLayout.value?.let { layout ->
            val updatedKeys = layout.keys.toMutableList().apply {
                val index = indexOfFirst { it.row == key.row && it.column == key.column }
                if (index >= 0) {
                    set(index, updatedKey)
                }
            }
            
            _keyboardLayout.value = layout.copy(keys = updatedKeys)
            // Update modified keys count
            _modifiedKeysCount.value = updatedKeys.count { it.isModified }
        }
        
        // If this was the selected key, update it
        if (_selectedKey.value?.row == key.row && _selectedKey.value?.column == key.column) {
            _selectedKey.value = updatedKey
        }
    }
    
    fun startScan() {
        bleService.startScan()
        
        // Auto-stop scan after 10 seconds if not manually stopped
        viewModelScope.launch {
            delay(10000) // 10 seconds
            if (_isScanning.value) {
                stopScan()
            }
        }
    }
    
    fun stopScan() {
        bleService.stopScan()
    }
    
    fun connectToDevice(deviceAddress: String) {
        Log.d(TAG, "Attempting to connect to device: $deviceAddress")
        bleService.connectToDevice(deviceAddress)
        
        // Log that we've asked the BleService to connect
        Log.d(TAG, "Connection request sent to BleService")
    }
    
    fun disconnect() {
        bleService.disconnect()
        // Clear layout and keycodes data when disconnecting
        _layoutData.value = null
        _keycodesData.value = null
        _keyboardLayout.value = null
        _syncStatus.value = SyncStatus.INIT // Reset to INIT state when disconnecting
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
        Log.d(TAG, "showDeviceSelectionDialog() called")
        _showDeviceSelectionDialog.value = true
        Log.d(TAG, "Dialog value set to: ${_showDeviceSelectionDialog.value}")
    }
    
    /**
     * Hide the device selection dialog
     */
    fun hideDeviceSelectionDialog() {
        Log.d(TAG, "hideDeviceSelectionDialog() called")
        _showDeviceSelectionDialog.value = false
    }
    
    /**
     * Set the sync target device and store it in preferences
     */
    fun setSyncTargetDevice(deviceAddress: String) {
        _syncTargetDevice.value = deviceAddress
        prefs.edit().putString("syncTargetDevice", deviceAddress).apply()
        hideDeviceSelectionDialog()
        
        // Connect to the device
        connectToDevice(deviceAddress)
    }
    
    /**
     * Clear the sync target device from preferences
     */
    fun clearSyncTargetDevice() {
        _syncTargetDevice.value = null
        prefs.edit().remove("syncTargetDevice").apply()
        disconnect()
    }
    
    /**
     * Sync the keyboard layout with the device
     * If we don't have a sync target, this will show the device selection dialog
     * If we're not connected, connect first
     * Only upload layout changes if we've already downloaded and modified the layout
     */
    fun syncKeyboard() {
        Log.d(TAG, "syncKeyboard() called")
        val targetDevice = _syncTargetDevice.value
        
        if (targetDevice == null) {
            Log.d(TAG, "No target device, showing device selection dialog")
            _showDeviceSelectionDialog.value = true
            Log.d(TAG, "Dialog value after setting: ${_showDeviceSelectionDialog.value}")
            return
        }
        
        // Check connection status
        if (_connectionStatus.value != "Connected") {
            // Not connected, connect first
            Log.d(TAG, "Not connected, connecting to device first")
            connectToDevice(targetDevice)
            _syncStatus.value = SyncStatus.SYNCING
            return
        }
        
        // Check if we have a layout (downloaded from keyboard)
        if (_keyboardLayout.value == null) {
            Log.d(TAG, "No layout data available, need to download from keyboard first")
            _connectionStatus.value = "Waiting for keyboard data..."
            bleService.refreshKeyboardData()
            return
        }
        
        // If we have modified keys, send layout update
        if (_modifiedKeysCount.value > 0) {
            Log.d(TAG, "Found ${_modifiedKeysCount.value} modified keys, sending layout update")
            val layout = _keyboardLayout.value!!
            val layoutJson = KeyboardLayoutParser.generateLayoutJson(layout)
            bleService.sendLayoutUpdate(layoutJson)
            _syncStatus.value = SyncStatus.SYNCING
        } else {
            Log.d(TAG, "No modified keys found, nothing to sync")
            _syncStatus.value = SyncStatus.SYNCED
        }
    }
    
    /**
     * Handle sync conflicts
     * This is called when the device rejects our layout update due to version mismatch
     */
    fun handleSyncConflict(newLayoutData: String) {
        val currentLayout = _keyboardLayout.value ?: return
        
        // Parse the new layout from the device
        val newLayout = KeyboardLayoutParser.parse(newLayoutData, _keycodesData.value, _totalLayers.value) ?: return
        
        // Merge the layouts (taking the higher version and our modified keys)
        val mergedLayout = KeyboardLayoutParser.mergeLayouts(currentLayout, newLayout)
        
        // Update our layout
        _keyboardLayout.value = mergedLayout
        _syncStatus.value = SyncStatus.ERROR
        
        // Update modified keys count
        _modifiedKeysCount.value = mergedLayout.keys.count { it.isModified }
    }
    
    override fun onCleared() {
        super.onCleared()
        bleService.disconnect()
    }
}