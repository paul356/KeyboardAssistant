// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64 as AndroidBase64
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val TAG = "MainViewModel"
    private val bleService = BleService(application.applicationContext)
    private val prefs: SharedPreferences = application.getSharedPreferences("KeyboardAssistant", Context.MODE_PRIVATE)

    // All UI state combined in a single object
    private val _keyboardState = MutableStateFlow(KeyboardState())
    val keyboardState = _keyboardState.asStateFlow()

    // Store original layout data for comparison (baseline from keyboard)
    private var originalLayoutData: String? = null
    private var originalKeycodesData: String? = null
    private var originalLayout: KeyboardLayout? = null

    // Track when we're expecting data refresh after successful sync (to reset baseline)
    private var expectingPostSyncRefresh = false

    // Persisted flag to track sync attempts in progress
    private var isSyncAttemptInProgress: Boolean = false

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

    // Saved layout states
    private val _savedLayouts = MutableStateFlow<List<SavedLayout>>(emptyList())
    val savedLayouts = _savedLayouts.asStateFlow()

    private val _showSavedLayoutsDialog = MutableStateFlow(false)
    val showSavedLayoutsDialog = _showSavedLayoutsDialog.asStateFlow()

    private val _showSaveLayoutDialog = MutableStateFlow(false)
    val showSaveLayoutDialog = _showSaveLayoutDialog.asStateFlow()

    // New dialog state for disconnect instructions
    private val _showDisconnectInstructionsDialog = MutableStateFlow(false)
    val showDisconnectInstructionsDialog = _showDisconnectInstructionsDialog.asStateFlow()

    private val _disconnectInstructionsData = MutableStateFlow<DisconnectInstructionsData?>(null)
    val disconnectInstructionsData = _disconnectInstructionsData.asStateFlow()

    // Macro states
    private val _macroState = MutableStateFlow(MacroState())
    val macroState = _macroState.asStateFlow()

    // Tab selection
    private val _selectedTab = MutableStateFlow(MainTab.KEYBOARD)
    val selectedTab = _selectedTab.asStateFlow()

    // Password vault backup state
    private val _passwordsState = MutableStateFlow<PasswordsUiState>(
        PasswordsUiState.Disconnected(BleConnectionState.Disconnected.toStatusString())
    )
    val passwordsState = _passwordsState.asStateFlow()

    private val _passwordsExporting = MutableStateFlow(false)
    val passwordsExporting = _passwordsExporting.asStateFlow()

    private val base64Encoder = Base64TextEncoder { bytes ->
        AndroidBase64.encodeToString(bytes, AndroidBase64.NO_WRAP)
    }

    private val localBackupCoordinator = PasswordVaultLocalBackupCoordinator(
        store = PasswordBackupLocalStore(application.filesDir),
        base64 = base64Encoder
    )

    private val vaultSyncCoordinator = PasswordVaultSyncCoordinator(
        cacheStore = PasswordVaultCacheStore(application.filesDir),
        legacyStore = PasswordBackupLocalStore(application.filesDir),
        base64 = base64Encoder
    )

    private val vaultRevisionReader: VaultRevisionReader = object : VaultRevisionReader {
        override suspend fun readRevision(): VaultRevisionResult =
            bleService.readPasswordVaultRevision()
    }

    private val _vaultSyncState = MutableStateFlow(PasswordVaultSyncSnapshot())
    val vaultSyncState = _vaultSyncState.asStateFlow()

    private val _pendingBackupImport = MutableStateFlow<PendingBackupImport?>(null)
    val pendingBackupImport = _pendingBackupImport.asStateFlow()

    private val _lastPasswordImportOutcome =
        MutableStateFlow<PasswordImportOutcome?>(null)
    val lastPasswordImportOutcome = _lastPasswordImportOutcome.asStateFlow()

    private val _pendingRestoreConfirmation =
        MutableStateFlow<RestoreKeyboardConfirmation?>(null)
    val pendingRestoreConfirmation = _pendingRestoreConfirmation.asStateFlow()

    private val _localBackupStatus = MutableStateFlow<LocalBackupStatus>(LocalBackupStatus.None)
    val localBackupStatus = _localBackupStatus.asStateFlow()

    private val _passwordAdminSupported = MutableStateFlow(false)
    val passwordAdminSupported = _passwordAdminSupported.asStateFlow()

    private val _passwordManagementState = MutableStateFlow(PasswordManagementUiState())
    val passwordManagementState = _passwordManagementState.asStateFlow()

    private var passwordVaultJob: Job? = null
    private var passwordVaultGeneration = 0
    private var passwordAdminJob: Job? = null
    private var passwordAdminGeneration = 0
    private var activePasswordAdminRequest: PasswordAdminRequest? = null
    private var vaultSyncLoadToken = 0L
    private val vaultSyncMutex = Mutex()
    private var vaultSyncEpoch = 0L

    private data class KeyboardVaultData(
        val address: String,
        val revision: ULong,
        val deviceName: String,
        val meta: VaultMeta,
        val records: List<VaultRecord>
    )

    private var lastKeyboardVault: KeyboardVaultData? = null

    // User notification state
    private val _userMessage = MutableStateFlow<String?>(null)
    val userMessage = _userMessage.asStateFlow()

    init {
        // Load saved sync target device
        _syncTargetDevice.value = prefs.getString("syncTargetDevice", null)
        _syncTargetDeviceName.value = prefs.getString("syncTargetDeviceName", null)
        _selectedPhysicalLayout.value = prefs.getString("selectedPhysicalLayout", null)

        // Restore sync attempt flag
        isSyncAttemptInProgress = prefs.getBoolean("isSyncAttemptInProgress", false)
        Log.d(TAG, "Restored sync attempt in progress flag: $isSyncAttemptInProgress")

        // Load saved layouts
        loadSavedLayouts()

        // Load last local encrypted backup status off the main thread; only
        // apply it if no newer save has been requested since the load started.
        val localBackupLoadToken = localBackupCoordinator.currentToken()
        viewModelScope.launch {
            val loadedStatus = localBackupCoordinator.loadStatusForToken(localBackupLoadToken)
            if (loadedStatus != null &&
                localBackupCoordinator.isLatestToken(localBackupLoadToken)
            ) {
                _localBackupStatus.value = loadedStatus
            }
        }

        // Load the per-address cache and legacy snapshot status off the main
        // thread; a target switch or newer load invalidates the token.
        loadVaultSyncDiskState(_syncTargetDevice.value, reset = true)

        // Observe BLE connection state
        viewModelScope.launch {
            bleService.connectionState.collectLatest { state ->
                // Update UI state
                when (state) {
                    is BleConnectionState.Disconnected -> {
                        // Reset post-sync refresh flag on disconnect
                        expectingPostSyncRefresh = false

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

                        // Save sync attempt flag when entering Connecting state
                        isSyncAttemptInProgress = true
                        prefs.edit().putBoolean("isSyncAttemptInProgress", true).apply()
                        Log.d(TAG, "Saved sync attempt in progress flag")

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

                    is BleConnectionState.ReadingMacroData -> {
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.SYNCING
                        )
                    }

                    is BleConnectionState.Connected -> {
                        _isScanning.value = false

                        // Clear sync attempt flag when successfully connected
                        isSyncAttemptInProgress = false
                        prefs.edit().putBoolean("isSyncAttemptInProgress", false).apply()
                        Log.d(TAG, "Cleared sync attempt in progress flag - successfully connected")

                        // Update keyboard state with connected status FIRST
                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state
                        )

                        // Process the layout and keycode data
                        if (state.layoutData != null && state.keycodesData != null) {
                            // We have both layout and keycode data, update keyboard layout
                            updateKeyboardLayout(state.layoutData, state.keycodesData)

                            // Check if we have a pending saved layout to load
                            pendingSavedLayoutToLoad?.let { layoutName ->
                                pendingSavedLayoutToLoad = null
                                Log.d(TAG, "Remote data downloaded, now loading pending saved layout: $layoutName")
                                val savedLayout = _savedLayouts.value.find { it.name == layoutName }
                                if (savedLayout != null) {
                                    loadSavedLayoutInternal(savedLayout)
                                }
                            }
                        }

                        // Process macro data if available
                        if (state.macroData.isNotEmpty()) {
                            Log.d(TAG, "Updating macro state with ${state.macroData.size} macros from BLE")
                            updateMacrosFromBle(state.macroData)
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

                        // Clear sync attempt flag when connection fails
                        isSyncAttemptInProgress = false
                        prefs.edit().putBoolean("isSyncAttemptInProgress", false).apply()
                        Log.d(TAG, "Cleared sync attempt in progress flag - connection error: ${state.message}")

                        // Reset post-sync refresh flag on error
                        if (expectingPostSyncRefresh) {
                            expectingPostSyncRefresh = false
                            Log.d(TAG, "Reset post-sync refresh flag due to error: ${state.message}")
                        }

                        _keyboardState.value = _keyboardState.value.copy(
                            bleConnectionState = state,
                            syncStatus = SyncStatus.ERROR
                        )
                    }
                }

                val passwordPhase = passwordConnectionPhase(state)
                if (passwordPhase != PasswordConnectionPhase.CONNECTED) {
                    vaultSyncEpoch++
                    cancelPasswordVaultRead()
                    cancelPasswordAdminOperation()
                    _passwordAdminSupported.value = false
                    lastKeyboardVault = null
                    publishVaultSyncState(
                        PasswordVaultSyncStateReducer.onDisconnected(
                            _vaultSyncState.value
                        ).copy(restorePortAvailable = false)
                    )
                } else {
                    updateRestorePortAvailability()
                    val addressRaw = (state as? BleConnectionState.Connected)?.deviceAddress
                        ?: _syncTargetDevice.value
                    if (VaultCacheAddress.normalize(addressRaw) != _vaultSyncState.value.address) {
                        cancelPasswordVaultRead()
                        cancelPasswordAdminOperation()
                        loadVaultSyncDiskState(addressRaw, reset = true)
                    }
                    if (_vaultSyncState.value.keyboard is KeyboardSyncState.Disconnected) {
                        publishVaultSyncState(
                            PasswordVaultSyncStateReducer.onNotSynced(
                                _vaultSyncState.value
                            )
                        )
                    }
                }
                _passwordsState.value = PasswordVaultStateReducer.onConnectionState(
                    _passwordsState.value,
                    passwordPhase,
                    state.toStatusString()
                )
                if (passwordPhase == PasswordConnectionPhase.CONNECTED &&
                    _selectedTab.value == MainTab.PASSWORDS &&
                    _passwordsState.value === PasswordsUiState.Idle
                ) {
                    refreshPasswords()
                }
            }
        }
    }

    private fun passwordConnectionPhase(state: BleConnectionState): PasswordConnectionPhase {
        return when (state) {
            is BleConnectionState.Connected -> PasswordConnectionPhase.CONNECTED
            is BleConnectionState.Scanning -> PasswordConnectionPhase.SCANNING
            is BleConnectionState.Disconnected -> PasswordConnectionPhase.DISCONNECTED
            is BleConnectionState.Error -> PasswordConnectionPhase.ERROR
            else -> PasswordConnectionPhase.CONNECTING
        }
    }

    private fun currentSyncAddressRaw(): String? {
        return (_keyboardState.value.bleConnectionState as? BleConnectionState.Connected)
            ?.deviceAddress
            ?: _syncTargetDevice.value
    }

    private fun currentSyncAddress(): String? {
        return VaultCacheAddress.normalize(currentSyncAddressRaw())
    }

    private fun reconcilePendingDialogs() {
        val snapshot = _vaultSyncState.value
        val management = _passwordManagementState.value
        val exporting = _passwordsExporting.value
        val address = currentSyncAddress()
        _pendingBackupImport.value = PasswordImportFlow.onStateChanged(
            pending = _pendingBackupImport.value,
            snapshot = snapshot,
            currentAddress = address,
            managementBusy = management.busy,
            managementRequiresRefresh = management.requiresRefresh,
            exporting = exporting
        )
        _pendingRestoreConfirmation.value = PasswordRestoreFlow.onStateChanged(
            confirmation = _pendingRestoreConfirmation.value,
            snapshot = snapshot,
            currentAddress = address,
            managementBusy = management.busy,
            managementRequiresRefresh = management.requiresRefresh,
            exporting = exporting
        )
    }

    private fun publishVaultSyncState(state: PasswordVaultSyncSnapshot) {
        _vaultSyncState.value = state
        reconcilePendingDialogs()
    }

    private fun publishPasswordManagementState(state: PasswordManagementUiState) {
        _passwordManagementState.value = state
        reconcilePendingDialogs()
    }

    private fun publishPasswordsExporting(exporting: Boolean) {
        _passwordsExporting.value = exporting
        reconcilePendingDialogs()
    }

    private fun publishRestoreRequiresRefresh(address: String, epoch: Long, required: Boolean) {
        if (epoch != vaultSyncEpoch) return
        val state = _vaultSyncState.value
        if (state.address != address) return
        if (state.restoreRequiresRefresh == required) return
        publishVaultSyncState(
            PasswordVaultSyncStateReducer.onRestoreRequiresRefresh(state, required)
        )
    }

    private fun invalidatePendingDialogs() {
        _pendingBackupImport.value = PasswordImportFlow.onBusyChanged(
            _pendingBackupImport.value,
            true
        )
        _pendingRestoreConfirmation.value = PasswordRestoreFlow.onBusyChanged(
            _pendingRestoreConfirmation.value,
            true
        )
    }

    private fun loadVaultSyncDiskState(addressRaw: String?, reset: Boolean) {
        val token = ++vaultSyncLoadToken
        val normalized = VaultCacheAddress.normalize(addressRaw)
        if (reset) {
            vaultSyncEpoch++
            lastKeyboardVault = null
            publishVaultSyncState(
                PasswordVaultSyncStateReducer.onTargetChanged(
                    _vaultSyncState.value,
                    normalized
                )
            )
        } else {
            publishVaultSyncState(
                PasswordVaultSyncStateReducer.onLoading(
                    _vaultSyncState.value.copy(address = normalized)
                )
            )
        }
        viewModelScope.launch {
            vaultSyncMutex.withLock {
                if (token != vaultSyncLoadToken) return@withLock
                val disk = vaultSyncCoordinator.loadSnapshot(normalized)
                if (token != vaultSyncLoadToken) return@withLock
                val state = _vaultSyncState.value
                if (normalized != null && state.address != normalized) return@withLock
                publishVaultSyncState(
                    state.copy(
                        address = normalized,
                        cache = disk.cache,
                        legacySnapshot = disk.legacySnapshot,
                        loading = false
                    )
                )
            }
        }
    }

    /**
     * Update the keyboard layout with raw layout and keycode data
     */
    private fun updateKeyboardLayout(layoutData: String, keycodesData: String) {
        try {
            // Check if this is a post-sync refresh (after successful upload)
            val isPostSyncRefresh = expectingPostSyncRefresh
            if (isPostSyncRefresh) {
                expectingPostSyncRefresh = false
                Log.d(TAG, "Processing post-sync data refresh - will reset baseline")
            }

            // Store original data for comparison
            originalLayoutData = layoutData
            originalKeycodesData = keycodesData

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
                if (isPostSyncRefresh) {
                    // Post-sync refresh: reset original layout to new baseline (changes have been synced)
                    originalLayout = layout.copy(
                        keys = layout.keys.map { key ->
                            key.copy(isModified = false, modifiedLayers = emptySet())
                        }
                    )
                    Log.d(TAG, "Reset original layout baseline after successful sync")
                } else {
                    // Regular download: store original layout for comparison
                    originalLayout = layout.copy()
                    Log.d(TAG, "Stored original layout for comparison")
                }

                // Use the extracted physical layout name if available
                if (layout.keyboardName != null) {
                    _selectedPhysicalLayout.value = layout.keyboardName
                    // Save to preferences
                    prefs.edit().putString("selectedPhysicalLayout", layout.keyboardName).apply()
                    Log.d(TAG, "Using physical layout from JSON: ${layout.keyboardName}")
                }

                val modifiedKeysCount = calculateModifiedKeysCount(layout)
                _keyboardState.value = _keyboardState.value.copy(
                    keyboardLayout = layout,
                    modifiedKeysCount = modifiedKeysCount,
                    syncStatus = if (modifiedKeysCount > 0) SyncStatus.NOT_SYNCED else SyncStatus.SYNCED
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

    /**
     * Calculate the modified keys count by comparing with original layout
     */
    private fun calculateModifiedKeysCount(currentLayout: KeyboardLayout): Int {
        val originalKeys = originalLayout?.keys ?: return currentLayout.keys.count { it.isModified }

        var modifiedCount = 0
        for (currentKey in currentLayout.keys) {
            val originalKey = originalKeys.find { it.row == currentKey.row && it.column == currentKey.column }
            if (originalKey != null) {
                // Compare layer codes with original
                for ((layer, code) in currentKey.layerCodes) {
                    val originalCode = originalKey.layerCodes[layer]
                    if (originalCode != null && originalCode != code) {
                        modifiedCount++
                        break // Only count each key once, regardless of how many layers are modified
                    }
                }
            }
        }

        Log.d(TAG, "Calculated modified keys count: $modifiedCount (comparing against original layout)")
        return modifiedCount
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

        // Check if the code is actually different from the original (not just current)
        val originalKey = originalLayout?.keys?.find { it.row == key.row && it.column == key.column }
        val originalCode = originalKey?.layerCodes?.get(layer)
        val isCodeDifferent = originalCode != null && originalCode != code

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
        val modifiedKeysCount = calculateModifiedKeysCount(updatedLayout)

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
        cancelPasswordVaultRead()
        cancelPasswordAdminOperation()
        loadVaultSyncDiskState(deviceAddress, reset = true)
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
        cancelPasswordVaultRead()
        cancelPasswordAdminOperation()
        loadVaultSyncDiskState(null, reset = true)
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

        // Priority 1: If we have modified keys or macros, upload them immediately (preserves local changes)
        val modifiedMacrosCount = getModifiedMacrosCount()
        if (currentState.modifiedKeysCount > 0 || modifiedMacrosCount > 0) {
            Log.d(TAG, "Found ${currentState.modifiedKeysCount} modified keys and $modifiedMacrosCount modified macros")

            // Send keyboard layout updates if there are modified keys
            if (currentState.modifiedKeysCount > 0) {
                val layout = currentState.keyboardLayout
                if (layout != null) {
                    Log.d(TAG, "Generating layout JSON for ${currentState.modifiedKeysCount} modified keys...")
                    val layoutJson = KeyboardLayoutParser.generateLayoutJson(layout)
                    Log.d(TAG, "Generated layout JSON: ${layoutJson.take(200)}...") // Log first 200 chars
                    Log.d(TAG, "Sending layout update to device...")

                    // Mark that we're expecting a post-sync refresh
                    expectingPostSyncRefresh = true

                    bleService.sendLayoutUpdate(layoutJson)
                }
            }

            // Send macro updates if there are modified macros
            if (modifiedMacrosCount > 0) {
                Log.d(TAG, "Sending macro updates to device...")
                sendMacroUpdates()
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
     * Check if a sync attempt is currently in progress (persisted across activity recreation)
     */
    fun isSyncAttemptInProgress(): Boolean {
        return isSyncAttemptInProgress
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

        // Update our layout with proper modified keys calculation
        _keyboardState.value = _keyboardState.value.copy(
            keyboardLayout = mergedLayout,
            syncStatus = SyncStatus.ERROR,
            modifiedKeysCount = calculateModifiedKeysCount(mergedLayout)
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
        return KeyboardDimensionsRepository.getAvailableLayoutNames()
    }

    override fun onCleared() {
        cancelPasswordVaultRead()
        cancelPasswordAdminOperation()
        super.onCleared()
        bleService.disconnect()
    }

    // Saved Layout Management Functions

    /**
     * Load saved layouts from SharedPreferences
     */
    private fun loadSavedLayouts() {
        try {
            val savedLayoutsJson = prefs.getString("savedLayouts", "[]") ?: "[]"
            val layouts = mutableListOf<SavedLayout>()

            val jsonArray = JSONArray(savedLayoutsJson)
            for (i in 0 until jsonArray.length()) {
                val layoutJson = jsonArray.getJSONObject(i)
                val savedLayout = parseSavedLayoutFromJson(layoutJson)
                if (savedLayout != null) {
                    layouts.add(savedLayout)
                }
            }

            _savedLayouts.value = layouts.sortedByDescending { it.timestamp }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading saved layouts", e)
            _savedLayouts.value = emptyList()
        }
    }

    /**
     * Parse a SavedLayout from JSON
     */
    private fun parseSavedLayoutFromJson(json: JSONObject): SavedLayout? {
        return try {
            val name = json.getString("name")
            val keyboardName = if (json.has("keyboardName")) json.getString("keyboardName") else null
            val timestamp = json.getLong("timestamp")
            val layoutJson = json.getJSONObject("keyboardLayout")

            // Parse the keyboard layout
            val keyboardLayout = parseKeyboardLayoutFromJson(layoutJson)
            if (keyboardLayout != null) {
                SavedLayout(name, keyboardName, timestamp, keyboardLayout)
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing saved layout from JSON", e)
            null
        }
    }

    /**
     * Parse a KeyboardLayout from JSON
     */
    private fun parseKeyboardLayoutFromJson(json: JSONObject): KeyboardLayout? {
        return try {
            val rows = json.getInt("rows")
            val columns = json.getInt("columns")
            val totalLayers = json.getInt("totalLayers")
            val version = json.optInt("version", 1)
            val keyboardName = if (json.has("keyboardName")) json.getString("keyboardName") else null

            // Parse layer names
            val layerNamesArray = json.getJSONArray("layerNames")
            val layerNames = mutableListOf<String>()
            for (i in 0 until layerNamesArray.length()) {
                layerNames.add(layerNamesArray.getString(i))
            }

            // Parse keys
            val keysArray = json.getJSONArray("keys")
            val keys = mutableListOf<KeyboardKey>()
            for (i in 0 until keysArray.length()) {
                val keyJson = keysArray.getJSONObject(i)
                val key = parseKeyboardKeyFromJson(keyJson)
                if (key != null) {
                    keys.add(key)
                }
            }

            KeyboardLayout(
                rows = rows,
                columns = columns,
                keys = keys,
                totalLayers = totalLayers,
                version = version,
                layerNames = layerNames,
                keyboardName = keyboardName
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing keyboard layout from JSON", e)
            null
        }
    }

    /**
     * Parse a KeyboardKey from JSON
     */
    private fun parseKeyboardKeyFromJson(json: JSONObject): KeyboardKey? {
        return try {
            val row = json.getInt("row")
            val column = json.getInt("column")
            val width = json.optDouble("width", 1.0).toFloat()
            val height = json.optDouble("height", 1.0).toFloat()
            val isModified = json.optBoolean("isModified", false)

            // Parse layer codes
            val layerCodesJson = json.getJSONObject("layerCodes")
            val layerCodes = mutableMapOf<Int, String>()
            val layerCodesKeys = layerCodesJson.keys()
            while (layerCodesKeys.hasNext()) {
                val key = layerCodesKeys.next()
                layerCodes[key.toInt()] = layerCodesJson.getString(key)
            }

            // Parse display labels if present
            val displayLabels = mutableMapOf<Int, String>()
            if (json.has("displayLabels")) {
                val displayLabelsJson = json.getJSONObject("displayLabels")
                val displayLabelsKeys = displayLabelsJson.keys()
                while (displayLabelsKeys.hasNext()) {
                    val key = displayLabelsKeys.next()
                    displayLabels[key.toInt()] = displayLabelsJson.getString(key)
                }
            }

            // Parse modified layers if present
            val modifiedLayers = mutableSetOf<Int>()
            if (json.has("modifiedLayers")) {
                val modifiedLayersArray = json.getJSONArray("modifiedLayers")
                for (i in 0 until modifiedLayersArray.length()) {
                    modifiedLayers.add(modifiedLayersArray.getInt(i))
                }
            }

            KeyboardKey(
                row = row,
                column = column,
                width = width,
                height = height,
                layerCodes = layerCodes,
                displayLabels = displayLabels,
                isModified = isModified,
                modifiedLayers = modifiedLayers
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing keyboard key from JSON", e)
            null
        }
    }

    /**
     * Save the current keyboard layout with a given name
     */
    fun saveCurrentLayout(name: String) {
        val currentLayout = _keyboardState.value.keyboardLayout
        if (currentLayout == null || currentLayout.keys.isEmpty()) {
            Log.w(TAG, "Cannot save empty layout")
            return
        }

        val savedLayout = SavedLayout(
            name = name,
            keyboardName = currentLayout.keyboardName,
            timestamp = System.currentTimeMillis(),
            keyboardLayout = currentLayout
        )

        val currentLayouts = _savedLayouts.value.toMutableList()

        // Remove existing layout with same name if it exists
        currentLayouts.removeAll { it.name == name }

        // Add new layout
        currentLayouts.add(savedLayout)

        // Sort by timestamp (newest first)
        val sortedLayouts = currentLayouts.sortedByDescending { it.timestamp }

        _savedLayouts.value = sortedLayouts
        saveSavedLayoutsToPrefs()

        Log.d(TAG, "Saved layout: $name")
    }

    /**
     * Load a saved layout by name
     */
    fun loadSavedLayout(name: String) {
        val savedLayout = _savedLayouts.value.find { it.name == name }
        if (savedLayout == null) {
            Log.w(TAG, "Saved layout not found: $name")
            return
        }

        // Check if we need to download remote data first
        val currentState = _keyboardState.value.bleConnectionState
        val hasRemoteData = currentState is BleConnectionState.Connected &&
                           currentState.layoutData != null &&
                           currentState.keycodesData != null

        if (!hasRemoteData) {
            // We need to download remote data first to establish baseline for comparison
            Log.d(TAG, "Remote data not available, downloading before loading saved layout")

            // Store the layout name to load after download completes
            pendingSavedLayoutToLoad = name

            // Check if we're connected
            val targetDevice = _syncTargetDevice.value
            if (targetDevice != null && currentState is BleConnectionState.Connected) {
                // Connected but missing data, refresh it
                bleService.refreshKeyboardData()
            } else if (targetDevice != null) {
                // Not connected, connect first
                connectToDevice(targetDevice)
            } else {
                // No target device, show device selection
                _showDeviceSelectionDialog.value = true
                Log.w(TAG, "No target device set for downloading remote data")
            }
            return
        }

        // We have remote data, proceed with loading the saved layout
        loadSavedLayoutInternal(savedLayout)
    }

    // Track pending saved layout to load after remote data download
    private var pendingSavedLayoutToLoad: String? = null

    /**
     * Internal method to actually load a saved layout after ensuring remote data is available
     */
    private fun loadSavedLayoutInternal(savedLayout: SavedLayout) {
        Log.d(TAG, "Loading saved layout: ${savedLayout.name}")

        // Check if the saved layout's keyboard name matches the current one
        val currentKeyboardName = _keyboardState.value.keyboardLayout?.keyboardName
        if (savedLayout.keyboardName != null && currentKeyboardName != null &&
            savedLayout.keyboardName != currentKeyboardName) {
            val message = "Cannot load layout from a different keyboard '${savedLayout.keyboardName}'. The current keyboard is '$currentKeyboardName'."
            Log.w(TAG, message)
            showUserMessage(message)
            return
        }

        // Set the saved layout as current
        val modifiedKeysCount = calculateModifiedKeysCount(savedLayout.keyboardLayout)
        _keyboardState.value = _keyboardState.value.copy(
            keyboardLayout = savedLayout.keyboardLayout,
            modifiedKeysCount = modifiedKeysCount,
            isModified = modifiedKeysCount > 0,
            syncStatus = if (modifiedKeysCount > 0) SyncStatus.NOT_SYNCED else SyncStatus.SYNCED
        )
        _totalLayers.value = savedLayout.keyboardLayout.totalLayers
        _currentLayer.value = 0

        Log.d(TAG, "Loaded saved layout: ${savedLayout.name} with ${calculateModifiedKeysCount(savedLayout.keyboardLayout)} modified keys")
    }

    /**
     * Delete a saved layout by name
     */
    fun deleteSavedLayout(name: String) {
        val currentLayouts = _savedLayouts.value.toMutableList()
        currentLayouts.removeAll { it.name == name }
        _savedLayouts.value = currentLayouts
        saveSavedLayoutsToPrefs()

        Log.d(TAG, "Deleted saved layout: $name")
    }

    /**
     * Save the current saved layouts to SharedPreferences
     */
    private fun saveSavedLayoutsToPrefs() {
        try {
            val jsonArray = JSONArray()
            _savedLayouts.value.forEach { savedLayout ->
                val layoutJson = savedLayoutToJson(savedLayout)
                if (layoutJson != null) {
                    jsonArray.put(layoutJson)
                }
            }

            prefs.edit().putString("savedLayouts", jsonArray.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Error saving layouts to preferences", e)
        }
    }

    /**
     * Convert a SavedLayout to JSON
     */
    private fun savedLayoutToJson(savedLayout: SavedLayout): JSONObject? {
        return try {
            val json = JSONObject()
            json.put("name", savedLayout.name)
            if (savedLayout.keyboardName != null) {
                json.put("keyboardName", savedLayout.keyboardName)
            }
            json.put("timestamp", savedLayout.timestamp)

            val layoutJson = keyboardLayoutToJson(savedLayout.keyboardLayout)
            if (layoutJson != null) {
                json.put("keyboardLayout", layoutJson)
                json
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error converting saved layout to JSON", e)
            null
        }
    }

    /**
     * Convert a KeyboardLayout to JSON
     */
    private fun keyboardLayoutToJson(layout: KeyboardLayout): JSONObject? {
        return try {
            val json = JSONObject()
            json.put("rows", layout.rows)
            json.put("columns", layout.columns)
            json.put("totalLayers", layout.totalLayers)
            json.put("version", layout.version)
            if (layout.keyboardName != null) {
                json.put("keyboardName", layout.keyboardName)
            }

            // Layer names
            val layerNamesArray = JSONArray()
            layout.layerNames.forEach { layerNamesArray.put(it) }
            json.put("layerNames", layerNamesArray)

            // Keys
            val keysArray = JSONArray()
            layout.keys.forEach { key ->
                val keyJson = keyboardKeyToJson(key)
                if (keyJson != null) {
                    keysArray.put(keyJson)
                }
            }
            json.put("keys", keysArray)

            json
        } catch (e: Exception) {
            Log.e(TAG, "Error converting keyboard layout to JSON", e)
            null
        }
    }

    /**
     * Convert a KeyboardKey to JSON
     */
    private fun keyboardKeyToJson(key: KeyboardKey): JSONObject? {
        return try {
            val json = JSONObject()
            json.put("row", key.row)
            json.put("column", key.column)
            json.put("width", key.width)
            json.put("height", key.height)
            json.put("isModified", key.isModified)

            // Layer codes
            val layerCodesJson = JSONObject()
            key.layerCodes.forEach { (layer, code) ->
                layerCodesJson.put(layer.toString(), code)
            }
            json.put("layerCodes", layerCodesJson)

            // Display labels
            if (key.displayLabels.isNotEmpty()) {
                val displayLabelsJson = JSONObject()
                key.displayLabels.forEach { (layer, label) ->
                    displayLabelsJson.put(layer.toString(), label)
                }
                json.put("displayLabels", displayLabelsJson)
            }

            // Modified layers
            if (key.modifiedLayers.isNotEmpty()) {
                val modifiedLayersArray = JSONArray()
                key.modifiedLayers.forEach { modifiedLayersArray.put(it) }
                json.put("modifiedLayers", modifiedLayersArray)
            }

            json
        } catch (e: Exception) {
            Log.e(TAG, "Error converting keyboard key to JSON", e)
            null
        }
    }

    // Dialog management functions
    fun showSavedLayoutsDialog() {
        _showSavedLayoutsDialog.value = true
    }

    fun hideSavedLayoutsDialog() {
        _showSavedLayoutsDialog.value = false
    }

    fun showSaveLayoutDialog() {
        _showSaveLayoutDialog.value = true
    }

    fun hideSaveLayoutDialog() {
        _showSaveLayoutDialog.value = false
    }

    /**
     * Show the disconnect instructions dialog
     */
    fun showDisconnectInstructionsDialog(deviceAddress: String, deviceName: String) {
        _disconnectInstructionsData.value = DisconnectInstructionsData(deviceAddress, deviceName)
        _showDisconnectInstructionsDialog.value = true
    }

    /**
     * Hide the disconnect instructions dialog
     */
    fun hideDisconnectInstructionsDialog() {
        _showDisconnectInstructionsDialog.value = false
        _disconnectInstructionsData.value = null
    }

    /**
     * Open Bluetooth settings from disconnect instructions dialog
     */
    fun openBluetoothSettingsFromDialog() {
        try {
            val intent = android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
            intent.flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
            getApplication<Application>().startActivity(intent)
            Log.d(TAG, "Opened Bluetooth settings from disconnect instructions dialog")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open Bluetooth settings from dialog: ${e.message}", e)
        }
        hideDisconnectInstructionsDialog()
    }

    // Macro Management Functions

    /**
     * Set the selected tab
     */
    fun setSelectedTab(tab: MainTab) {
        _selectedTab.value = tab
        if (tab == MainTab.PASSWORDS &&
            _keyboardState.value.bleConnectionState is BleConnectionState.Connected &&
            _passwordsState.value === PasswordsUiState.Idle
        ) {
            refreshPasswords()
        }
    }

    // Password vault backup operations

    private fun cancelPasswordVaultRead() {
        val job = passwordVaultJob
        passwordVaultJob = null
        passwordVaultGeneration++
        job?.cancel()
        // Also cancel any in-flight BLE backup operation explicitly. BleService
        // keeps the GATT operation marked in-flight until its callback drains.
        bleService.cancelPasswordVaultRead()
    }

    private fun cancelPasswordAdminOperation() {
        val job = passwordAdminJob
        passwordAdminJob = null
        passwordAdminGeneration++
        activePasswordAdminRequest?.clearSecrets()
        activePasswordAdminRequest = null
        job?.cancel()
        bleService.cancelPasswordAdminOperation()
        publishPasswordManagementState(
            PasswordManagementReducer.onDisconnected(_passwordManagementState.value)
        )
    }

    private suspend fun readKeyboardRevisionState(): KeyboardSyncState {
        return KeyboardSyncStateMapper.fromRevisionResult(vaultRevisionReader.readRevision())
    }

    private fun setVaultSyncBusy(busy: Boolean) {
        publishVaultSyncState(
            PasswordVaultSyncStateReducer.onBusy(
                _vaultSyncState.value,
                busy
            )
        )
    }

    private fun updateRestorePortAvailability() {
        val supported = _keyboardState.value.bleConnectionState is BleConnectionState.Connected &&
            bleService.isPasswordAdminSupported()
        if (_passwordAdminSupported.value != supported) {
            _passwordAdminSupported.value = supported
        }
        val state = _vaultSyncState.value
        if (state.restorePortAvailable != supported) {
            publishVaultSyncState(state.copy(restorePortAvailable = supported))
        }
    }

    private fun clearVaultSyncBusyIfCurrent(epoch: Long) {
        if (epoch == vaultSyncEpoch) {
            setVaultSyncBusy(false)
        }
    }

    /**
     * Applies the pure direction matrix to a completed keyboard vault read,
     * loads the address cache and legacy snapshot off the main thread, and
     * performs only the automatic download/initialization/migration actions.
     * Never pushes local changes to the keyboard or overwrites conflicts.
     */
    private suspend fun applyKeyboardSyncRead(
        result: VaultReadResult,
        deviceName: String,
        addressRaw: String?,
        isCurrent: () -> Boolean
    ): PasswordVaultSyncDecision? {
        val normalizedAddress = VaultCacheAddress.normalize(addressRaw)
        val keyboardState: KeyboardSyncState
        val meta: VaultMeta?
        val records: List<VaultRecord>
        when (result) {
            VaultReadResult.Uninitialized -> {
                keyboardState = KeyboardSyncState.Synced.noVault()
                meta = null
                records = emptyList()
            }
            is VaultReadResult.Empty -> {
                meta = result.meta
                records = emptyList()
                keyboardState = readKeyboardRevisionState()
            }
            is VaultReadResult.Records -> {
                meta = result.meta
                records = result.records
                keyboardState = readKeyboardRevisionState()
            }
            is VaultReadResult.Unsupported -> {
                keyboardState = KeyboardSyncState.FirmwareUnsupported
                meta = null
                records = emptyList()
            }
            else -> {
                if (isCurrent()) {
                    publishVaultSyncState(
                        PasswordVaultSyncStateReducer.onNotSynced(_vaultSyncState.value)
                    )
                }
                return null
            }
        }
        if (!isCurrent()) return null
        val disk = vaultSyncCoordinator.loadSnapshot(normalizedAddress)
        if (!isCurrent()) return null
        if (VaultCacheAddress.normalize(currentSyncAddressRaw()) != normalizedAddress) return null
        val current = _vaultSyncState.value
        val confirmed = current.legacyMigrationConfirmed &&
            current.address == normalizedAddress
        var snapshot = PasswordVaultSyncStateReducer.onKeyboardSynced(
            current = current.copy(legacyMigrationConfirmed = confirmed),
            keyboard = keyboardState,
            cache = disk.cache,
            legacySnapshot = disk.legacySnapshot,
            address = normalizedAddress
        )
        val decision = snapshot.decision
        val synced = keyboardState as? KeyboardSyncState.Synced
        if (synced != null && synced.hasVault && synced.revisionSupported &&
            synced.revision != null && meta != null && normalizedAddress != null
        ) {
            val keyboardRevision = synced.revision
            lastKeyboardVault = KeyboardVaultData(
                address = normalizedAddress,
                revision = keyboardRevision,
                deviceName = deviceName,
                meta = meta,
                records = records
            )
            val retireLegacy = decision ==
                PasswordVaultSyncDecision.InitializeCacheAndRetireLegacy
            val shouldReplace = when (decision) {
                PasswordVaultSyncDecision.InitializeCacheFromKeyboard,
                PasswordVaultSyncDecision.InitializeCacheAndRetireLegacy,
                is PasswordVaultSyncDecision.ReplaceCacheFromKeyboard -> true
                else -> false
            }
            var legacyRetirementAttempted = false
            if (shouldReplace) {
                if (VaultCacheAddress.normalize(currentSyncAddressRaw()) != normalizedAddress) {
                    return null
                }
                legacyRetirementAttempted = retireLegacy
                val writeResult = vaultSyncCoordinator.replaceCacheFromKeyboard(
                    address = normalizedAddress,
                    revision = keyboardRevision,
                    deviceName = deviceName,
                    meta = meta,
                    records = records,
                    savedAt = vaultSyncCoordinator.currentTimestamp(),
                    retireLegacySnapshot = retireLegacy,
                    expectedPrevious = disk.cache.toExpectedPreviousCache(),
                    allowRevisionDowngrade = false
                )
                if (!isCurrent()) return null
                when (writeResult) {
                    is VaultCacheOperationResult.Saved -> {
                        snapshot = PasswordVaultSyncStateReducer.onCacheUpdated(
                            snapshot,
                            VaultCacheReadResult.Loaded(writeResult.entry)
                        )
                        if (retireLegacy && !writeResult.legacyRetirementPending) {
                            snapshot = snapshot.copy(
                                legacySnapshot = LegacySnapshotReadResult.Missing,
                                legacyMigrationConfirmed = false
                            )
                        } else if (writeResult.legacyRetirementPending) {
                            Log.w(
                                TAG,
                                "Legacy snapshot retirement pending: " +
                                    (writeResult.legacyRetirementErrorClassName ?: "unknown")
                            )
                        }
                    }
                    is VaultCacheOperationResult.Failed ->
                        Log.w(
                            TAG,
                            "Local password cache update failed: ${writeResult.errorClassName}"
                        )
                    is VaultCacheOperationResult.Rejected ->
                        Log.w(TAG, "Local password cache update rejected: ${writeResult.reason}")
                    VaultCacheOperationResult.NoLocalCache -> Unit
                }
            }
            if (!legacyRetirementAttempted &&
                snapshot.legacyMigrationConfirmed &&
                snapshot.legacySnapshot is LegacySnapshotReadResult.Present &&
                snapshot.cache is VaultCacheReadResult.Loaded
            ) {
                when (val retirement = vaultSyncCoordinator.retireLegacySnapshot()) {
                    LegacyRetirementResult.Retired,
                    LegacyRetirementResult.Missing -> {
                        snapshot = snapshot.copy(
                            legacySnapshot = LegacySnapshotReadResult.Missing,
                            legacyMigrationConfirmed = false
                        )
                    }
                    is LegacyRetirementResult.Failed ->
                        Log.w(
                            TAG,
                            "Legacy snapshot retirement retry failed: ${retirement.errorClassName}"
                        )
                }
            }
        } else {
            lastKeyboardVault = null
        }
        if (isCurrent()) {
            publishVaultSyncState(snapshot)
        }
        return decision
    }

    /**
     * Re-reads the vault name list, metadata and encrypted records from the keyboard.
     * Only valid parsed records are kept; malformed records are listed by name.
     */
    fun refreshPasswords() {
        if (_passwordManagementState.value.busy || _vaultSyncState.value.busy ||
            _vaultSyncState.value.loading
        ) {
            return
        }
        val connectionState = _keyboardState.value.bleConnectionState
        if (connectionState !is BleConnectionState.Connected) {
            _passwordsState.value = PasswordVaultStateReducer.onConnectionState(
                _passwordsState.value,
                passwordConnectionPhase(connectionState),
                connectionState.toStatusString()
            )
            return
        }
        if (_passwordsState.value === PasswordsUiState.Loading) {
            return
        }
        cancelPasswordVaultRead()
        invalidatePendingDialogs()
        val generation = passwordVaultGeneration
        val epoch = vaultSyncEpoch
        passwordVaultJob = viewModelScope.launch {
            vaultSyncMutex.withLock {
                if (generation != passwordVaultGeneration || epoch != vaultSyncEpoch) {
                    return@withLock
                }
                setVaultSyncBusy(true)
                try {
                    _passwordsState.value = PasswordsUiState.Loading
                    val result = try {
                        bleService.readPasswordVault()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        VaultReadResult.Error(
                            "Password vault read failed: ${e.javaClass.simpleName}"
                        )
                    }
                    if (generation != passwordVaultGeneration || epoch != vaultSyncEpoch) {
                        return@withLock
                    }
                    if (result is VaultReadResult.Cancelled) {
                        if (_keyboardState.value.bleConnectionState is BleConnectionState.Connected) {
                            _passwordsState.value = PasswordsUiState.Error(
                                "Password vault read was interrupted by another keyboard operation"
                            )
                        }
                        return@withLock
                    }
                    val nextState = PasswordVaultStateReducer.fromVaultResult(result)
                    _passwordsState.value = nextState
                    if (result is VaultReadResult.Unsupported) {
                        _passwordAdminSupported.value = false
                        val state = _vaultSyncState.value
                        if (state.restorePortAvailable) {
                            publishVaultSyncState(state.copy(restorePortAvailable = false))
                        }
                    } else {
                        updateRestorePortAvailability()
                    }
                    if (result !is VaultReadResult.Error && result !is VaultReadResult.Cancelled) {
                        publishPasswordManagementState(
                            PasswordManagementReducer.onRefreshCompleted(
                                _passwordManagementState.value
                            )
                        )
                    }
                    val deviceName = passwordBackupDeviceName()
                    val decision = applyKeyboardSyncRead(
                        result = result,
                        deviceName = deviceName,
                        addressRaw = currentSyncAddressRaw(),
                        isCurrent = {
                            generation == passwordVaultGeneration && epoch == vaultSyncEpoch
                        }
                    )
                    if (decision == PasswordVaultSyncDecision.UnsupportedFirmware &&
                        _vaultSyncState.value.cache is VaultCacheReadResult.Missing &&
                        generation == passwordVaultGeneration && epoch == vaultSyncEpoch
                    ) {
                        // Old-firmware fallback only for genuinely unsupported firmware
                        // (never transient revision errors or while a v3 cache exists).
                        localBackupCoordinator.prepareRefreshBackup(
                            result = result,
                            deviceName = deviceName
                        )?.let { scheduleLocalVaultBackup(it) }
                    }
                } finally {
                    if (generation == passwordVaultGeneration && epoch == vaultSyncEpoch) {
                        clearVaultSyncBusyIfCurrent(epoch)
                    }
                }
            }
        }
    }

    // Password vault management operations (name-keyed E104/E105)

    fun clearPasswordManagementFeedback() {
        publishPasswordManagementState(
            PasswordManagementReducer.clearFeedback(_passwordManagementState.value)
        )
    }

    private fun currentVaultRecords(): List<VaultRecord>? {
        return when (val state = _passwordsState.value) {
            is PasswordsUiState.Empty -> emptyList()
            is PasswordsUiState.Records -> state.records
            else -> null
        }
    }

    private fun rejectIfAdminUnavailable(opcode: Int): Boolean {
        if (_vaultSyncState.value.busy || _vaultSyncState.value.loading) {
            showUserMessage("Password sync operation in progress")
            return true
        }
        val current = _passwordManagementState.value
        val connected = _keyboardState.value.bleConnectionState is BleConnectionState.Connected
        val decision = PasswordAdminEntryGuard.evaluate(
            current = current,
            opcode = opcode,
            connected = connected,
            adminSupported = {
                val supported = bleService.isPasswordAdminSupported()
                _passwordAdminSupported.value = supported
                supported
            }
        )
        if (decision is PasswordAdminEntryDecision.Rejected) {
            publishPasswordManagementState(decision.state)
            return true
        }
        return false
    }

    private fun reportPasswordAdminValidation(
        opcode: Int,
        error: PasswordAdminValidationError
    ) {
        publishPasswordManagementState(
            PasswordManagementReducer.onValidationError(
                _passwordManagementState.value,
                opcode,
                error
            )
        )
    }

    fun setupPasswordVault(localPassword: String) {
        val opcode = PasswordAdminOpcodes.SETUP
        if (rejectIfAdminUnavailable(opcode)) return
        if (_passwordsState.value !is PasswordsUiState.Uninitialized) {
            val message = if (_passwordsState.value is PasswordsUiState.Empty ||
                _passwordsState.value is PasswordsUiState.Records
            ) {
                PasswordAdminMessages.describe(PasswordAdminStatus.ALREADY_INITIALIZED)
            } else {
                "Password vault cannot be set up right now"
            }
            publishPasswordManagementState(
                PasswordManagementReducer.onLocalRejection(
                    current = _passwordManagementState.value,
                    opcode = opcode,
                    message = message
                )
            )
            return
        }
        val localBytes = PasswordSecretRules.toAsciiBytes(localPassword)
        if (localBytes == null) {
            reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_LOCAL_PASSWORD)
            return
        }
        launchPasswordAdmin(opcode, PasswordAdminRequest.setup(localBytes))
    }

    fun addPassword(
        newName: String,
        generate: Boolean,
        charsetMask: Int,
        genLen: Int,
        manualSecret: String,
        localPassword: String
    ) {
        val opcode = PasswordAdminOpcodes.ADD
        if (rejectIfAdminUnavailable(opcode)) return
        val records = currentVaultRecords()
        if (records == null) {
            publishPasswordManagementState(
                PasswordManagementReducer.onLocalRejection(
                    current = _passwordManagementState.value,
                    opcode = opcode,
                    message = PasswordAdminMessages.describe(PasswordAdminStatus.NOT_INITIALIZED)
                )
            )
            return
        }
        PasswordManagementValidation.addNameError(newName, records)?.let {
            reportPasswordAdminValidation(opcode, it)
            return
        }
        val localBytes = PasswordSecretRules.toAsciiBytes(localPassword)
        if (localBytes == null) {
            reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_LOCAL_PASSWORD)
            return
        }
        if (generate) {
            if (!PasswordCharsetBits.isValidMask(charsetMask)) {
                localBytes.fill(0)
                reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_CHARSET_MASK)
                return
            }
            if (!PasswordGenerationRules.isValidLength(genLen)) {
                localBytes.fill(0)
                reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_GENERATION_LENGTH)
                return
            }
            launchPasswordAdmin(
                opcode,
                PasswordAdminRequest.addGenerate(localBytes, newName, charsetMask, genLen)
            )
        } else {
            val secretBytes = PasswordSecretRules.toAsciiBytes(manualSecret)
            if (secretBytes == null) {
                localBytes.fill(0)
                reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_SECRET)
                return
            }
            launchPasswordAdmin(
                opcode,
                PasswordAdminRequest.addManual(localBytes, newName, secretBytes)
            )
        }
    }

    fun updatePassword(
        targetName: String,
        rename: Boolean,
        newName: String,
        replacePassword: Boolean,
        generate: Boolean,
        charsetMask: Int,
        genLen: Int,
        manualSecret: String,
        localPassword: String
    ) {
        val opcode = PasswordAdminOpcodes.UPDATE
        if (rejectIfAdminUnavailable(opcode)) return
        val records = currentVaultRecords()
        if (records == null) {
            publishPasswordManagementState(
                PasswordManagementReducer.onLocalRejection(
                    current = _passwordManagementState.value,
                    opcode = opcode,
                    message = PasswordAdminMessages.describe(PasswordAdminStatus.NOT_INITIALIZED)
                )
            )
            return
        }
        PasswordManagementValidation.targetNameError(targetName, records)?.let {
            reportPasswordAdminValidation(opcode, it)
            return
        }
        if (!rename && !replacePassword) {
            reportPasswordAdminValidation(opcode, PasswordAdminValidationError.NOTHING_TO_UPDATE)
            return
        }
        if (rename) {
            PasswordManagementValidation.renameNameError(newName, targetName, records)?.let {
                reportPasswordAdminValidation(opcode, it)
                return
            }
        }
        val localBytes = PasswordSecretRules.toAsciiBytes(localPassword)
        if (localBytes == null) {
            reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_LOCAL_PASSWORD)
            return
        }
        var secretBytes = ByteArray(0)
        var mode = PasswordAdminLimits.MODE_GENERATE
        var mask = 0
        var length = 0
        if (replacePassword) {
            if (generate) {
                if (!PasswordCharsetBits.isValidMask(charsetMask)) {
                    localBytes.fill(0)
                    reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_CHARSET_MASK)
                    return
                }
                if (!PasswordGenerationRules.isValidLength(genLen)) {
                    localBytes.fill(0)
                    reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_GENERATION_LENGTH)
                    return
                }
                mask = charsetMask
                length = genLen
            } else {
                mode = PasswordAdminLimits.MODE_MANUAL
                val bytes = PasswordSecretRules.toAsciiBytes(manualSecret)
                if (bytes == null) {
                    localBytes.fill(0)
                    reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_SECRET)
                    return
                }
                secretBytes = bytes
            }
        }
        val flags = (if (rename) PasswordAdminFlags.RENAME else 0) or
            (if (replacePassword) PasswordAdminFlags.REPLACE_PASSWORD else 0)
        val request = PasswordAdminRequest(
            opcode = opcode,
            flags = flags,
            mode = mode,
            charsetMask = mask,
            genLen = length,
            localPassword = localBytes,
            targetName = targetName,
            newName = if (rename) newName else "",
            secret = secretBytes
        )
        launchPasswordAdmin(opcode, request)
    }

    fun deletePassword(targetName: String, localPassword: String) {
        val opcode = PasswordAdminOpcodes.DELETE
        if (rejectIfAdminUnavailable(opcode)) return
        val records = currentVaultRecords()
        if (records == null) {
            publishPasswordManagementState(
                PasswordManagementReducer.onLocalRejection(
                    current = _passwordManagementState.value,
                    opcode = opcode,
                    message = PasswordAdminMessages.describe(PasswordAdminStatus.NOT_INITIALIZED)
                )
            )
            return
        }
        PasswordManagementValidation.targetNameError(targetName, records)?.let {
            reportPasswordAdminValidation(opcode, it)
            return
        }
        val localBytes = PasswordSecretRules.toAsciiBytes(localPassword)
        if (localBytes == null) {
            reportPasswordAdminValidation(opcode, PasswordAdminValidationError.INVALID_LOCAL_PASSWORD)
            return
        }
        launchPasswordAdmin(opcode, PasswordAdminRequest.delete(localBytes, targetName))
    }

    private fun launchPasswordAdmin(opcode: Int, request: PasswordAdminRequest) {
        val current = _passwordManagementState.value
        val stateRejection = PasswordAdminEntryGuard.rejectForState(current, opcode)
        if (stateRejection != null) {
            request.clearSecrets()
            publishPasswordManagementState(stateRejection)
            return
        }
        val generation = ++passwordAdminGeneration
        activePasswordAdminRequest = request
        publishPasswordManagementState(PasswordManagementReducer.onStart(current, opcode))
        passwordAdminJob = viewModelScope.launch {
            val outcome = try {
                bleService.executePasswordAdmin(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PasswordAdminOutcome.TransportError(
                    message = "Password operation failed: ${e.javaClass.simpleName}. " +
                        "Refresh the vault before retrying.",
                    requiresRefresh = true
                )
            } finally {
                request.clearSecrets()
                if (activePasswordAdminRequest === request) {
                    activePasswordAdminRequest = null
                }
            }
            if (generation != passwordAdminGeneration) {
                return@launch
            }
            handlePasswordAdminOutcome(opcode, outcome, generation)
        }
    }

    private suspend fun handlePasswordAdminOutcome(
        opcode: Int,
        outcome: PasswordAdminOutcome,
        generation: Int
    ) {
        var reloadedOk = true
        var pendingLocalBackup: LocalVaultBackup? = null
        val requiresReload = outcome is PasswordAdminOutcome.Completed &&
            PasswordManagementPolicy.requiresReload(opcode, outcome.result.status)
        if (requiresReload) {
            val epoch = vaultSyncEpoch
            vaultSyncMutex.withLock {
                if (generation != passwordAdminGeneration || epoch != vaultSyncEpoch) {
                    return@withLock
                }
                setVaultSyncBusy(true)
                try {
                    val result = try {
                        bleService.readPasswordVault()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        VaultReadResult.Error(
                            "Password vault read failed: ${e.javaClass.simpleName}"
                        )
                    }
                    if (generation != passwordAdminGeneration || epoch != vaultSyncEpoch) {
                        return@withLock
                    }
                    val currentBefore = _passwordsState.value
                    val reloadedState = PasswordVaultStateReducer.fromVaultResult(result)
                    val nextState = PasswordManagementFlow.nextVaultState(
                        current = currentBefore,
                        opcode = opcode,
                        outcome = outcome,
                        reloadedState = reloadedState
                    )
                    _passwordsState.value = nextState
                    updateRestorePortAvailability()
                    reloadedOk = result is VaultReadResult.Uninitialized ||
                        result is VaultReadResult.Empty ||
                        result is VaultReadResult.Records
                    val deviceName = passwordBackupDeviceName()
                    val syncDecision = applyKeyboardSyncRead(
                        result = result,
                        deviceName = deviceName,
                        addressRaw = currentSyncAddressRaw(),
                        isCurrent = {
                            generation == passwordAdminGeneration &&
                                epoch == vaultSyncEpoch
                        }
                    )
                    if (reloadedOk &&
                        syncDecision == PasswordVaultSyncDecision.UnsupportedFirmware &&
                        _vaultSyncState.value.cache is VaultCacheReadResult.Missing
                    ) {
                        pendingLocalBackup = localBackupCoordinator.prepareAdminReloadBackup(
                            current = currentBefore,
                            opcode = opcode,
                            outcome = outcome,
                            reloadedState = reloadedState,
                            reloadedOk = reloadedOk,
                            deviceName = deviceName
                        )
                    }
                } finally {
                    if (generation == passwordAdminGeneration && epoch == vaultSyncEpoch) {
                        clearVaultSyncBusyIfCurrent(epoch)
                    }
                }
            }
        }
        if (generation != passwordAdminGeneration) return
        publishPasswordManagementState(
            PasswordManagementReducer.onOutcome(
                current = _passwordManagementState.value,
                opcode = opcode,
                outcome = outcome,
                reloadedOk = reloadedOk
            )
        )
        passwordAdminJob = null
        pendingLocalBackup?.let { scheduleLocalVaultBackup(it) }
    }

    /**
     * Explicit export gate used before opening the SAF document picker. When
     * unavailable, reports a clear message and returns false.
     */
    fun requestPasswordBackupExport(): Boolean {
        if (_passwordManagementState.value.busy) {
            showUserMessage("Password operation in progress")
            return false
        }
        val gate = _vaultSyncState.value.exportGate
        if (!gate.allowed) {
            showUserMessage(PasswordVaultExportGate.unavailableMessage(gate.reason))
            return false
        }
        return true
    }

    /**
     * Writes the active per-address local cache as a v3 backup JSON document
     * (`vault_revision = A`) to the user-chosen SAF document [uri]. Export never
     * increments the revision, never clears pending and never modifies cache.
     */
    fun exportPasswordBackup(uri: Uri, fileName: String) {
        if (_passwordManagementState.value.busy) {
            showUserMessage("Password operation in progress")
            return
        }
        if (_passwordsExporting.value) {
            return
        }
        val gate = _vaultSyncState.value.exportGate
        if (!gate.allowed) {
            showUserMessage(PasswordVaultExportGate.unavailableMessage(gate.reason))
            return
        }
        val address = currentSyncAddress()
        if (address == null) {
            showUserMessage(PasswordVaultExportGate.unavailableMessage(ExportGateReason.NO_CACHE))
            return
        }
        val exportedAt = vaultSyncCoordinator.currentTimestamp()
        publishVaultSyncState(
            PasswordVaultSyncStateReducer.onExporting(
                _vaultSyncState.value,
                true
            )
        )
        publishPasswordsExporting(true)
        viewModelScope.launch {
            val exportPort = ExplicitBackupExportPort { payload, _ ->
                val stream = getApplication<Application>().contentResolver
                    .openOutputStream(uri, "wt")
                    ?: throw IOException("Unable to open output stream")
                stream.use { output ->
                    output.write(payload.toByteArray(Charsets.UTF_8))
                }
            }
            val result = try {
                vaultSyncCoordinator.exportExplicit(
                    address = address,
                    fileName = fileName,
                    exportedAt = exportedAt,
                    port = exportPort
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, LocalBackupFailureLog.exportMessage(e.javaClass.simpleName))
                VaultBackupExportResult.Failed(e.javaClass.simpleName)
            } finally {
                val state = _vaultSyncState.value
                if (state.address == address) {
                    publishVaultSyncState(
                        PasswordVaultSyncStateReducer.onExporting(state, false)
                    )
                }
                publishPasswordsExporting(false)
            }
            when (result) {
                is VaultBackupExportResult.Exported ->
                    showUserMessage("Password backup saved: $fileName")
                VaultBackupExportResult.NoCache ->
                    showUserMessage(PasswordVaultExportGate.unavailableMessage(ExportGateReason.NO_CACHE))
                is VaultBackupExportResult.Unreadable ->
                    showUserMessage(
                        PasswordVaultExportGate.unavailableMessage(ExportGateReason.CACHE_UNREADABLE)
                    )
                is VaultBackupExportResult.Failed -> {
                    Log.e(TAG, LocalBackupFailureLog.exportMessage(result.errorClassName))
                    showUserMessage("Password backup export failed: $fileName")
                }
            }
        }
    }

    private fun importGateUnavailableMessage(reason: ImportGateReason): String =
        PasswordImportFlow.gateBlockedMessage(reason)

    /**
     * Entry gate before launching the SAF OpenDocument picker. Returns false
     * and shows the required synchronization guidance when the import gate or
     * an in-flight operation blocks import. Never writes to the keyboard or SAF.
     */
    fun requestPasswordBackupImport(): Boolean {
        if (_passwordManagementState.value.requiresRefresh) {
            showUserMessage(PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE)
            return false
        }
        if (_passwordManagementState.value.busy ||
            _passwordsExporting.value ||
            _vaultSyncState.value.exporting
        ) {
            showUserMessage(IMPORT_REQUIRES_SYNC_MESSAGE)
            return false
        }
        val state = _vaultSyncState.value
        if (state.loading || state.busy || !state.importGate.allowed) {
            showUserMessage(IMPORT_REQUIRES_SYNC_MESSAGE)
            return false
        }
        _pendingBackupImport.value = null
        return true
    }

    /**
     * Reads and strictly parses a user-selected JSON backup on an IO dispatcher
     * with a hard 256 KiB streaming cap and strict UTF-8 decoding. A successful
     * parse only creates a pending preview; cache mutation requires explicit
     * confirmation. No BLE/restore/export call is made here.
     */
    fun importPasswordBackupFromUri(uri: Uri) {
        if (_passwordManagementState.value.requiresRefresh) {
            showUserMessage(PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE)
            return
        }
        if (_passwordManagementState.value.busy ||
            _passwordsExporting.value ||
            _vaultSyncState.value.exporting ||
            _vaultSyncState.value.loading ||
            _vaultSyncState.value.busy ||
            !_vaultSyncState.value.importGate.allowed
        ) {
            showUserMessage(IMPORT_REQUIRES_SYNC_MESSAGE)
            return
        }
        val epoch = vaultSyncEpoch
        val address = currentSyncAddress()
        _pendingBackupImport.value = null
        viewModelScope.launch {
            val parseResult = withContext(Dispatchers.IO) {
                try {
                    val stream = getApplication<Application>().contentResolver
                        .openInputStream(uri)
                        ?: return@withContext PasswordImportParseResult.Failure(
                            "Unable to open backup file"
                        )
                    PasswordImportFileReader.readAndParse(stream)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    PasswordImportParseResult.Failure(
                        "Unable to read backup file: permission denied"
                    )
                } catch (e: Exception) {
                    PasswordImportParseResult.Failure(
                        "Unable to read backup file: ${e.javaClass.simpleName}"
                    )
                }
            }
            if (epoch != vaultSyncEpoch || currentSyncAddress() != address) return@launch
            when (parseResult) {
                is PasswordImportParseResult.Failure -> {
                    _pendingBackupImport.value = null
                    showUserMessage(parseResult.message)
                }
                is PasswordImportParseResult.Parsed -> {
                    val current = _vaultSyncState.value
                    val management = _passwordManagementState.value
                    if (management.requiresRefresh) {
                        showUserMessage(PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE)
                        return@launch
                    }
                    if (current.loading || current.busy || current.exporting ||
                        management.busy || _passwordsExporting.value
                    ) {
                        showUserMessage(IMPORT_REQUIRES_SYNC_MESSAGE)
                        return@launch
                    }
                    val gate = current.importGate
                    if (!gate.allowed) {
                        showUserMessage(importGateUnavailableMessage(gate.reason))
                        return@launch
                    }
                    val pending = PasswordImportFlow.beginPending(
                        snapshot = current,
                        parsed = parseResult.backup,
                        managementBusy = management.busy,
                        exporting = _passwordsExporting.value,
                        managementRequiresRefresh = management.requiresRefresh
                    )
                    if (pending == null || pending.address != current.address) {
                        showUserMessage(
                            importGateUnavailableMessage(
                                gate.reason.takeIf { it != ImportGateReason.ALLOWED }
                                    ?: ImportGateReason.CACHE_ADDRESS_MISMATCH
                            )
                        )
                        return@launch
                    }
                    _pendingBackupImport.value = pending
                }
            }
        }
    }

    fun cancelPendingBackupImport() {
        _pendingBackupImport.value = null
    }

    /**
     * Explicit overwrite confirmation for the pending preview. Revalidates the
     * production ImportGate and the exact preview-time cache snapshot inside
     * the serialized sync mutex before mutating the local cache.
     */
    fun confirmPendingBackupImport() {
        val pending = _pendingBackupImport.value ?: return
        _pendingBackupImport.value = null
        val current = _vaultSyncState.value
        val management = _passwordManagementState.value
        val blockReason = PasswordImportFlow.confirmBlockReason(
            pending = pending,
            snapshot = current,
            currentAddress = currentSyncAddress(),
            managementBusy = management.busy,
            exporting = _passwordsExporting.value,
            managementRequiresRefresh = management.requiresRefresh
        )
        if (blockReason != null) {
            _lastPasswordImportOutcome.value = blockReason.toOutcome()
            showUserMessage(blockReason.message)
            return
        }
        importBackupInternal(
            parsed = pending.parsed,
            expectedPreviousOverride = pending.expectedPrevious,
            expectedAddressOverride = pending.address,
            onResult = null
        )
    }

    /**
     * Downstream API: marks the current address cache as having local changes
     * pending sync (used by JSON import and local add/edit/delete).
     */
    fun markLocalChangePending() {
        val address = currentSyncAddress()
        if (address == null) {
            showUserMessage(PasswordVaultExportGate.unavailableMessage(ExportGateReason.NO_CACHE))
            return
        }
        val epoch = vaultSyncEpoch
        viewModelScope.launch {
            vaultSyncMutex.withLock {
                if (epoch != vaultSyncEpoch || currentSyncAddress() != address) return@withLock
                setVaultSyncBusy(true)
                try {
                    when (val result = vaultSyncCoordinator.markLocalChangePending(address)) {
                        is VaultCacheOperationResult.Saved ->
                            applyCacheMutationResult(address, result, epoch)
                        VaultCacheOperationResult.NoLocalCache ->
                            showUserMessage("No local cache for this keyboard")
                        is VaultCacheOperationResult.Rejected ->
                            showUserMessage("Local cache cannot be updated: ${result.reason}")
                        is VaultCacheOperationResult.Failed ->
                            Log.w(
                                TAG,
                                "Local cache pending update failed: ${result.errorClassName}"
                            )
                    }
                } finally {
                    clearVaultSyncBusyIfCurrent(epoch)
                }
            }
        }
    }

    /**
     * Downstream API: clears pending only after the keyboard accepted revision
     * A of this address cache; A itself is unchanged.
     */
    fun markLocalCacheAcceptedByKeyboard(
        address: String,
        revision: ULong
    ) {
        val epoch = vaultSyncEpoch
        viewModelScope.launch {
            vaultSyncMutex.withLock {
                if (epoch != vaultSyncEpoch) return@withLock
                setVaultSyncBusy(true)
                try {
                    when (val result = vaultSyncCoordinator.markAcceptedByKeyboard(address, revision)) {
                        is VaultCacheOperationResult.Saved ->
                            applyCacheMutationResult(address, result, epoch)
                        VaultCacheOperationResult.NoLocalCache ->
                            showUserMessage("No local cache for this keyboard")
                        is VaultCacheOperationResult.Rejected ->
                            showUserMessage("Local cache was not marked synced: ${result.reason}")
                        is VaultCacheOperationResult.Failed ->
                            Log.w(TAG, "Local cache accept update failed: ${result.errorClassName}")
                    }
                } finally {
                    clearVaultSyncBusyIfCurrent(epoch)
                }
            }
        }
    }

    fun markLocalCacheAcceptedByKeyboard(revision: ULong) {
        val address = currentSyncAddressRaw() ?: return
        markLocalCacheAcceptedByKeyboard(address, revision)
    }

    /**
     * Downstream API: applies a parsed backup to the active address cache only
     * when the production ImportGate allows it (A = A_old + 1, pending=true).
     * Never touches the keyboard or SAF. Exposes the outcome through state and
     * an optional callback; success reports "本地版本已变为 N".
     */
    fun importBackupIntoLocalCache(
        parsed: ParsedPasswordBackup,
        onResult: ((PasswordImportOutcome) -> Unit)? = null
    ) {
        importBackupInternal(
            parsed = parsed,
            expectedPreviousOverride = null,
            expectedAddressOverride = null,
            onResult = onResult
        )
    }

    private fun importBackupInternal(
        parsed: ParsedPasswordBackup,
        expectedPreviousOverride: ExpectedPreviousCache?,
        expectedAddressOverride: String?,
        onResult: ((PasswordImportOutcome) -> Unit)?
    ) {
        _pendingBackupImport.value = null

        fun finish(outcome: PasswordImportOutcome) {
            _lastPasswordImportOutcome.value = outcome
            showUserMessage(outcome.message)
            onResult?.invoke(outcome)
        }

        val initial = _vaultSyncState.value
        val initialManagement = _passwordManagementState.value
        if (initialManagement.requiresRefresh) {
            finish(PasswordImportOutcome.Failed(PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE))
            return
        }
        if (initialManagement.busy ||
            _passwordsExporting.value ||
            initial.loading || initial.busy || initial.exporting
        ) {
            finish(PasswordImportOutcome.Blocked(ImportGateReason.BUSY))
            return
        }
        val initialGate = initial.importGate
        if (!initialGate.allowed) {
            finish(PasswordImportOutcome.Blocked(initialGate.reason))
            return
        }
        val address = currentSyncAddress()
        if (address == null || initial.address != address ||
            (expectedAddressOverride != null && expectedAddressOverride != address)
        ) {
            finish(PasswordImportOutcome.Blocked(ImportGateReason.CACHE_ADDRESS_MISMATCH))
            return
        }
        val epoch = vaultSyncEpoch
        val initialExpected = expectedPreviousOverride ?: initial.cache.toExpectedPreviousCache()
        viewModelScope.launch {
            vaultSyncMutex.withLock {
                if (epoch != vaultSyncEpoch || currentSyncAddress() != address) {
                    finish(
                        PasswordImportOutcome.Failed(
                            "Import cancelled: keyboard target changed before writing the cache"
                        )
                    )
                    return@withLock
                }
                val current = _vaultSyncState.value
                val management = _passwordManagementState.value
                if (management.requiresRefresh) {
                    finish(
                        PasswordImportOutcome.Failed(
                            PasswordAdminMessages.REFRESH_REQUIRED_MESSAGE
                        )
                    )
                    return@withLock
                }
                if (management.busy ||
                    _passwordsExporting.value ||
                    current.loading || current.busy || current.exporting
                ) {
                    finish(PasswordImportOutcome.Blocked(ImportGateReason.BUSY))
                    return@withLock
                }
                if (current.address != address) {
                    finish(PasswordImportOutcome.Blocked(ImportGateReason.CACHE_ADDRESS_MISMATCH))
                    return@withLock
                }
                val gate = current.importGate
                if (!gate.allowed) {
                    finish(PasswordImportOutcome.Blocked(gate.reason))
                    return@withLock
                }
                if (current.cache.toExpectedPreviousCache() != initialExpected) {
                    finish(
                        PasswordImportOutcome.Rejected(
                            "Local cache changed since preview; review before importing again"
                        )
                    )
                    return@withLock
                }
                val expected = current.cache.toExpectedPreviousCache()
                setVaultSyncBusy(true)
                try {
                    val result = vaultSyncCoordinator.importBackup(
                        address = address,
                        backup = parsed,
                        gate = gate,
                        savedAt = vaultSyncCoordinator.currentTimestamp(),
                        expectedPrevious = expected
                    )
                    when (result) {
                        is VaultCacheOperationResult.Saved -> {
                            if (epoch != vaultSyncEpoch || currentSyncAddress() != address) {
                                finish(
                                    PasswordImportOutcome.Failed(
                                        "Import completed, but the keyboard target changed"
                                    )
                                )
                                return@withLock
                            }
                            applyCacheMutationResult(address, result, epoch)
                            _passwordsState.value =
                                PasswordVaultStateReducer.fromCacheEntry(result.entry)
                            finish(
                                PasswordImportOutcome.Imported(
                                    address = address,
                                    entry = result.entry
                                )
                            )
                        }
                        VaultCacheOperationResult.NoLocalCache ->
                            finish(
                                PasswordImportOutcome.Failed(
                                    "No local cache for this keyboard"
                                )
                            )
                        is VaultCacheOperationResult.Rejected ->
                            finish(PasswordImportOutcome.Rejected(result.reason))
                        is VaultCacheOperationResult.Failed -> {
                            Log.w(TAG, "Local cache import failed: ${result.errorClassName}")
                            finish(
                                PasswordImportOutcome.Failed(
                                    "Local cache import failed: ${result.errorClassName}. " +
                                        "The previous cache was kept unchanged."
                                )
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Local cache import failed: ${e.javaClass.simpleName}")
                    finish(
                        PasswordImportOutcome.Failed(
                            "Local cache import failed: ${e.javaClass.simpleName}. " +
                                "The previous cache was kept unchanged."
                        )
                    )
                } finally {
                    clearVaultSyncBusyIfCurrent(epoch)
                }
            }
        }
    }

    private fun applyCacheMutationResult(
        address: String?,
        result: VaultCacheOperationResult.Saved,
        epoch: Long = vaultSyncEpoch
    ) {
        if (epoch != vaultSyncEpoch) return
        val normalized = VaultCacheAddress.normalize(address) ?: return
        val state = _vaultSyncState.value
        if (state.address != normalized) return
        publishVaultSyncState(
            PasswordVaultSyncStateReducer.onCacheUpdated(
                state,
                VaultCacheReadResult.Loaded(result.entry)
            )
        )
    }

    /**
     * Explicit conflict resolution: use the keyboard's synced version, replacing
     * the local cache with A=K and pending=false. Never auto-invoked.
     */
    fun useKeyboardVersion() {
        val initial = _vaultSyncState.value
        if (initial.loading || initial.busy) {
            showUserMessage("Password sync operation in progress")
            return
        }
        val initialResolution = PasswordVaultSyncResolver.useKeyboardVersion(initial.engineInput)
        if (initialResolution !is VaultSyncResolution.ReplaceLocalWithKeyboard) {
            val reason = (initialResolution as? VaultSyncResolution.Rejected)?.reason
                ?: "No local conflict to resolve"
            showUserMessage(reason)
            return
        }
        val address = currentSyncAddress()
        if (address == null || initial.address != address) {
            showUserMessage("Refresh the password vault before resolving the conflict")
            return
        }
        val epoch = vaultSyncEpoch
        val initialCache = initial.cache.toExpectedPreviousCache()
        val initialKeyboard = initial.keyboard
        viewModelScope.launch {
            vaultSyncMutex.withLock {
                if (epoch != vaultSyncEpoch || currentSyncAddress() != address) return@withLock
                val current = _vaultSyncState.value
                if (current.loading || current.busy) {
                    showUserMessage("Password sync operation in progress")
                    return@withLock
                }
                if (current.address != address) return@withLock
                if (current.keyboard != initialKeyboard ||
                    current.cache.toExpectedPreviousCache() != initialCache
                ) {
                    showUserMessage("Password vault changed; review the conflict again")
                    return@withLock
                }
                val resolution = PasswordVaultSyncResolver.useKeyboardVersion(current.engineInput)
                if (resolution !is VaultSyncResolution.ReplaceLocalWithKeyboard) {
                    val reason = (resolution as? VaultSyncResolution.Rejected)?.reason
                        ?: "No local conflict to resolve"
                    showUserMessage(reason)
                    return@withLock
                }
                val data = lastKeyboardVault
                val synced = current.keyboard as? KeyboardSyncState.Synced
                if (data == null || data.address != address ||
                    synced == null || !synced.hasVault || !synced.revisionSupported ||
                    synced.revision == null || synced.revision != data.revision ||
                    resolution.keyboardRevision != data.revision
                ) {
                    showUserMessage("Refresh the password vault before resolving the conflict")
                    return@withLock
                }
                val expected = current.cache.toExpectedPreviousCache()
                setVaultSyncBusy(true)
                try {
                    val writeResult = vaultSyncCoordinator.replaceCacheFromKeyboard(
                        address = address,
                        revision = data.revision,
                        deviceName = data.deviceName,
                        meta = data.meta,
                        records = data.records,
                        savedAt = vaultSyncCoordinator.currentTimestamp(),
                        retireLegacySnapshot = resolution.retireLegacySnapshot,
                        expectedPrevious = expected,
                        allowRevisionDowngrade = true
                    )
                    when (writeResult) {
                        is VaultCacheOperationResult.Saved ->
                            applyCacheMutationResult(address, writeResult, epoch)
                        is VaultCacheOperationResult.Failed ->
                            Log.w(
                                TAG,
                                "Local cache conflict resolution failed: " +
                                    writeResult.errorClassName
                            )
                        is VaultCacheOperationResult.Rejected ->
                            showUserMessage("Local cache could not be replaced: ${writeResult.reason}")
                        VaultCacheOperationResult.NoLocalCache -> Unit
                    }
                } finally {
                    clearVaultSyncBusyIfCurrent(epoch)
                }
            }
        }
    }

    /**
     * Explicit confirmation for migrating the legacy v2 snapshot to the current
     * target keyboard. Validation and confirmation state changes happen only
     * inside the shared sync mutex/busy scope; a queued confirmation re-reads
     * the current snapshot and converges if a preceding refresh already
     * migrated or retired the legacy snapshot.
     */
    fun confirmLegacyMigration() {
        val initial = _vaultSyncState.value
        if (initial.loading || initial.busy) {
            showUserMessage("Password sync operation in progress")
            return
        }
        if (initial.legacySnapshot !is LegacySnapshotReadResult.Present) return
        val retryOnly = initial.cache is VaultCacheReadResult.Loaded
        if (!retryOnly && initial.cache !is VaultCacheReadResult.Missing) return
        val address = currentSyncAddress()
        if (address == null || initial.address != address) return
        val epoch = vaultSyncEpoch
        viewModelScope.launch {
            vaultSyncMutex.withLock {
                if (epoch != vaultSyncEpoch || currentSyncAddress() != address) return@withLock
                val pre = _vaultSyncState.value
                if (pre.loading || pre.busy || pre.address != address) return@withLock
                setVaultSyncBusy(true)
                try {
                    val current = _vaultSyncState.value
                    if (epoch != vaultSyncEpoch || currentSyncAddress() != address ||
                        current.address != address
                    ) {
                        return@withLock
                    }
                    val payload = lastKeyboardVault?.takeIf { it.address == address }
                    val plan = LegacyMigrationConfirmationPolicy.plan(
                        snapshot = current,
                        targetAddress = address,
                        keyboardPayloadRevision = payload?.revision
                    )
                    setLegacyConfirmationFlag(
                        LegacyMigrationConfirmationPolicy.confirmationFlag(plan),
                        address,
                        epoch
                    )
                    when (plan) {
                        LegacyMigrationConfirmationPlan.InvalidTarget,
                        LegacyMigrationConfirmationPlan.NothingToMigrate,
                        LegacyMigrationConfirmationPlan.AlreadyMigrated,
                        LegacyMigrationConfirmationPlan.ConfirmAndAwaitSync -> Unit
                        LegacyMigrationConfirmationPlan.RetryLegacyRetirement -> {
                            when (val retirement = vaultSyncCoordinator.retireLegacySnapshot()) {
                                LegacyRetirementResult.Retired,
                                LegacyRetirementResult.Missing -> {
                                    if (epoch == vaultSyncEpoch) {
                                        val state = _vaultSyncState.value
                                        if (state.address == address) {
                                            publishVaultSyncState(
                                                state.copy(
                                                    legacySnapshot = LegacySnapshotReadResult.Missing,
                                                    legacyMigrationConfirmed = false
                                                )
                                            )
                                        }
                                    }
                                }
                                is LegacyRetirementResult.Failed ->
                                    Log.w(
                                        TAG,
                                        "Legacy snapshot retirement retry failed: " +
                                            retirement.errorClassName
                                    )
                            }
                        }
                        is LegacyMigrationConfirmationPlan.MigrateNow -> {
                            val data = payload
                            if (data == null || data.revision != plan.revision) {
                                setLegacyConfirmationFlag(false, address, epoch)
                                showUserMessage(
                                    "Refresh the password vault before migrating the legacy snapshot"
                                )
                                return@withLock
                            }
                            val writeResult = vaultSyncCoordinator.replaceCacheFromKeyboard(
                                address = address,
                                revision = data.revision,
                                deviceName = data.deviceName,
                                meta = data.meta,
                                records = data.records,
                                savedAt = vaultSyncCoordinator.currentTimestamp(),
                                retireLegacySnapshot = true,
                                expectedPrevious = ExpectedPreviousCache.Missing,
                                allowRevisionDowngrade = false
                            )
                            when (writeResult) {
                                is VaultCacheOperationResult.Saved -> {
                                    if (epoch != vaultSyncEpoch) return@withLock
                                    val state = _vaultSyncState.value
                                    if (state.address == address) {
                                        var next = PasswordVaultSyncStateReducer.onCacheUpdated(
                                            state,
                                            VaultCacheReadResult.Loaded(writeResult.entry)
                                        )
                                        if (!writeResult.legacyRetirementPending) {
                                            next = next.copy(
                                                legacySnapshot = LegacySnapshotReadResult.Missing,
                                                legacyMigrationConfirmed = false
                                            )
                                        } else {
                                            next = next.copy(legacyMigrationConfirmed = true)
                                            showUserMessage(
                                                "Local cache created, but the legacy snapshot " +
                                                    "could not be removed. Retry on next sync or " +
                                                    "confirmation."
                                            )
                                        }
                                        publishVaultSyncState(next)
                                    }
                                }
                                is VaultCacheOperationResult.Rejected -> {
                                    setLegacyConfirmationFlag(false, address, epoch)
                                    showUserMessage(
                                        "Legacy migration did not write cache: ${writeResult.reason}"
                                    )
                                }
                                is VaultCacheOperationResult.Failed -> {
                                    setLegacyConfirmationFlag(false, address, epoch)
                                    Log.w(
                                        TAG,
                                        "Legacy snapshot migration failed: " +
                                            writeResult.errorClassName
                                    )
                                }
                                VaultCacheOperationResult.NoLocalCache -> {
                                    setLegacyConfirmationFlag(false, address, epoch)
                                }
                            }
                        }
                        is LegacyMigrationConfirmationPlan.Reject -> {
                            showUserMessage(plan.message)
                        }
                    }
                } catch (e: CancellationException) {
                    setLegacyConfirmationFlag(false, address, epoch)
                    throw e
                } catch (e: Exception) {
                    setLegacyConfirmationFlag(false, address, epoch)
                    Log.w(
                        TAG,
                        "Legacy snapshot confirmation failed: ${e.javaClass.simpleName}"
                    )
                } finally {
                    clearVaultSyncBusyIfCurrent(epoch)
                }
            }
        }
    }

    private fun setLegacyConfirmationFlag(
        value: Boolean?,
        address: String,
        epoch: Long
    ) {
        if (value == null || epoch != vaultSyncEpoch) return
        val state = _vaultSyncState.value
        if (state.address != address) return
        if (state.legacyMigrationConfirmed == value) return
        publishVaultSyncState(
            if (value) {
                PasswordVaultSyncStateReducer.onLegacyMigrationConfirmed(state)
            } else {
                PasswordVaultSyncStateReducer.onLegacyMigrationCancelled(state)
            }
        )
    }

    fun cancelLegacyMigration() {
        if (_vaultSyncState.value.busy || _vaultSyncState.value.loading) return
        // Cancel leaves the legacy snapshot and cache untouched.
        publishVaultSyncState(
            PasswordVaultSyncStateReducer.onLegacyMigrationCancelled(
                _vaultSyncState.value
            )
        )
    }

    /**
     * Restore entry triggered by the UI button. Never writes to the keyboard:
     * validates the resolver decision and port availability, then records an
     * immutable confirmation snapshot for the explicit warning dialog.
     */
    fun restoreKeyboardFromLocalCache() {
        val current = _vaultSyncState.value
        val management = _passwordManagementState.value
        if (PasswordRestoreFlow.requiresRefresh(current, management.requiresRefresh)) {
            showUserMessage(PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE)
            return
        }
        if (management.busy ||
            _passwordsExporting.value ||
            current.loading || current.busy || current.exporting
        ) {
            showUserMessage("Password operation in progress")
            return
        }
        val address = currentSyncAddress()
        val confirmation = PasswordRestoreFlow.buildConfirmation(
            snapshot = current,
            currentAddress = address,
            deviceName = passwordBackupDeviceName(),
            managementRequiresRefresh = management.requiresRefresh
        )
        if (confirmation == null) {
            if (!current.restorePortAvailable) {
                showUserMessage(
                    "Keyboard restore is unavailable: connect to a keyboard with " +
                        "E104/E105 support and refresh the vault."
                )
            } else {
                val resolution = PasswordVaultSyncResolver.restoreKeyboardFromLocal(
                    input = current.engineInput,
                    explicitConfirmation = true
                )
                showUserMessage(
                    (resolution as? VaultSyncResolution.Rejected)?.reason
                        ?: "Keyboard restore is not available"
                )
            }
            return
        }
        _pendingRestoreConfirmation.value = confirmation
    }

    fun cancelRestoreKeyboardFromLocal() {
        _pendingRestoreConfirmation.value = null
    }

    /**
     * Explicit restore confirmation. Revalidates address/cache/decision/port
     * under the serialized sync mutex, starts the BLE restore (BEGIN..COMMIT)
     * with A = local cache revision, clears pending only after COMMIT OK via
     * the coordinator, and optionally refreshes the list from the keyboard.
     * Unknown/cancelled outcomes set restoreRequiresRefresh until a successful
     * vault refresh; known failures and local cache/pending stay unchanged.
     */
    fun confirmRestoreKeyboardFromLocal() {
        val confirmation = _pendingRestoreConfirmation.value ?: return
        _pendingRestoreConfirmation.value = null
        val initial = _vaultSyncState.value
        val initialManagement = _passwordManagementState.value
        if (PasswordRestoreFlow.requiresRefresh(initial, initialManagement.requiresRefresh)) {
            showUserMessage(PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE)
            return
        }
        if (!PasswordRestoreFlow.isValid(
                confirmation = confirmation,
                snapshot = initial,
                currentAddress = currentSyncAddress(),
                managementBusy = initialManagement.busy,
                exporting = _passwordsExporting.value,
                managementRequiresRefresh = initialManagement.requiresRefresh
            )
        ) {
            showUserMessage("Password vault changed; review the restore confirmation again")
            return
        }
        val address = confirmation.address
        val epoch = vaultSyncEpoch
        viewModelScope.launch {
            var requestRefreshAfter = false
            var restoreAttempted = false
            try {
                vaultSyncMutex.withLock {
                    if (epoch != vaultSyncEpoch || currentSyncAddress() != address) {
                        showUserMessage("Password vault changed; restore was not started")
                        return@withLock
                    }
                    val current = _vaultSyncState.value
                    val management = _passwordManagementState.value
                    if (PasswordRestoreFlow.requiresRefresh(current, management.requiresRefresh)) {
                        showUserMessage(PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE)
                        return@withLock
                    }
                    if (!PasswordRestoreFlow.isValid(
                            confirmation = confirmation,
                            snapshot = current,
                            currentAddress = currentSyncAddress(),
                            managementBusy = management.busy,
                            exporting = _passwordsExporting.value,
                            managementRequiresRefresh = management.requiresRefresh
                        )
                    ) {
                        showUserMessage(
                            "Password vault changed; review the restore confirmation again"
                        )
                        return@withLock
                    }
                    val resolution = PasswordVaultSyncResolver.restoreKeyboardFromLocal(
                        input = current.engineInput,
                        explicitConfirmation = true
                    )
                    if (resolution !is VaultSyncResolution.RestoreKeyboardFromLocal ||
                        resolution.entry != confirmation.entry ||
                        resolution.keyboardRevision != confirmation.keyboardRevision
                    ) {
                        showUserMessage(
                            "Password vault changed; review the restore confirmation again"
                        )
                        return@withLock
                    }
                    if (!bleService.isPasswordAdminSupported()) {
                        showUserMessage(
                            "Firmware does not support password vault restore; local cache was kept unchanged."
                        )
                        return@withLock
                    }
                    setVaultSyncBusy(true)
                    try {
                        restoreAttempted = true
                        val outcome = try {
                            bleService.restorePasswordVault(
                                PasswordRestoreRequest(
                                    revision = confirmation.entry.localRevision,
                                    meta = confirmation.entry.meta,
                                    records = confirmation.entry.records,
                                    keyboardRevision = confirmation.keyboardRevision
                                )
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            PasswordRestoreOutcome.Failed(
                                stage = PasswordRestoreStage.TRANSPORT,
                                status = null,
                                message = "Restore failed: ${e.javaClass.simpleName}. " +
                                    "Restore outcome unknown; " +
                                    PasswordRestoreMessages.REFRESH_REQUIRED_MESSAGE + ".",
                                requiresRefresh = true,
                                transportError = true
                            )
                        }
                        if (epoch != vaultSyncEpoch || currentSyncAddress() != address) {
                            if (outcome is PasswordRestoreOutcome.Committed) {
                                showUserMessage(
                                    "Keyboard restore completed on the previous target; " +
                                        "local state for the new target was not modified."
                                )
                            }
                            return@withLock
                        }
                        val acceptedRevision = PasswordRestoreFlow.acceptedRevision(outcome)
                        if (acceptedRevision != null) {
                            when (val accepted = vaultSyncCoordinator.markAcceptedByKeyboard(
                                address = address,
                                revision = acceptedRevision
                            )) {
                                is VaultCacheOperationResult.Saved -> {
                                    if (epoch != vaultSyncEpoch ||
                                        currentSyncAddress() != address
                                    ) {
                                        return@withLock
                                    }
                                    applyCacheMutationResult(address, accepted, epoch)
                                    _passwordsState.value =
                                        PasswordVaultStateReducer.fromCacheEntry(accepted.entry)
                                    val refreshSucceeded = tryRefreshAfterRestore(
                                        address = address,
                                        epoch = epoch
                                    )
                                    val notice = PasswordRestoreFlow.noticeForOutcome(
                                        outcome = outcome,
                                        confirmation = confirmation,
                                        refreshSucceeded = refreshSucceeded
                                    )
                                    showUserMessage(
                                        listOfNotNull(notice.message, notice.detail)
                                            .joinToString(" ")
                                    )
                                }
                                VaultCacheOperationResult.NoLocalCache ->
                                    showUserMessage(
                                        "Restore committed, but the local cache was missing; " +
                                            "refresh to reload."
                                    )
                                is VaultCacheOperationResult.Rejected ->
                                    showUserMessage(
                                        "Restore committed, but local cache pending state " +
                                            "could not be cleared: ${accepted.reason}"
                                    )
                                is VaultCacheOperationResult.Failed -> {
                                    Log.w(
                                        TAG,
                                        "Restore local cache accept failed: " +
                                            accepted.errorClassName
                                    )
                                    showUserMessage(
                                        "Restore committed, but updating the local cache failed; " +
                                            "refresh to reload."
                                    )
                                }
                            }
                        } else {
                            if (PasswordRestoreFlow.outcomeRequiresRefresh(outcome)) {
                                publishRestoreRequiresRefresh(address, epoch, true)
                            }
                            val notice = PasswordRestoreFlow.noticeForOutcome(
                                outcome = outcome,
                                confirmation = confirmation,
                                refreshSucceeded = false
                            )
                            showUserMessage(
                                listOfNotNull(notice.message, notice.detail).joinToString(" ")
                            )
                            if (outcome is PasswordRestoreOutcome.Failed &&
                                outcome.status == PasswordRestoreStatus.REVISION_STALE
                            ) {
                                requestRefreshAfter = true
                            }
                        }
                    } finally {
                        clearVaultSyncBusyIfCurrent(epoch)
                    }
                }
            } catch (e: CancellationException) {
                if (restoreAttempted) {
                    publishRestoreRequiresRefresh(address, epoch, true)
                }
                throw e
            }
            if (requestRefreshAfter && epoch == vaultSyncEpoch &&
                currentSyncAddress() == address
            ) {
                refreshPasswords()
            }
        }
    }

    /**
     * Best-effort post-COMMIT reload of the password list from the keyboard
     * while still inside the sync mutex. Never increments A or pushes data.
     */
    private suspend fun tryRefreshAfterRestore(address: String, epoch: Long): Boolean {
        return try {
            val result = bleService.readPasswordVault()
            if (epoch != vaultSyncEpoch || currentSyncAddress() != address) return false
            if (result is VaultReadResult.Error ||
                result is VaultReadResult.Cancelled ||
                result is VaultReadResult.Unsupported
            ) {
                return false
            }
            _passwordsState.value = PasswordVaultStateReducer.fromVaultResult(result)
            applyKeyboardSyncRead(
                result = result,
                deviceName = passwordBackupDeviceName(),
                addressRaw = currentSyncAddressRaw(),
                isCurrent = {
                    epoch == vaultSyncEpoch && currentSyncAddress() == address
                }
            )
            _vaultSyncState.value.keyboard is KeyboardSyncState.Synced
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Post-restore vault refresh failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun passwordBackupDeviceName(): String {
        return (_keyboardState.value.bleConnectionState as? BleConnectionState.Connected)
            ?.deviceName
            ?: _syncTargetDeviceName.value
            ?: "Unknown Device"
    }

    /**
     * Schedules an App-private encrypted snapshot after a valid vault state
     * update. Never uses SAF/ContentResolver and never blocks vault controls;
     * failures keep the previous snapshot and surface non-blocking status.
     */
    private fun scheduleLocalVaultBackup(backup: LocalVaultBackup) {
        val token = localBackupCoordinator.nextToken()
        viewModelScope.launch {
            val result = localBackupCoordinator.saveSerialized(
                token = token,
                backup = backup
            )
            if (result is LocalBackupResult.Failed) {
                Log.w(TAG, LocalBackupFailureLog.message(result))
            }
            if (localBackupCoordinator.isLatestToken(token)) {
                _localBackupStatus.value =
                    LocalBackupStatusReducer.apply(_localBackupStatus.value, result)
            }
        }
    }

    /**
     * Show a user message (for Snackbar display)
     */
    fun showUserMessage(message: String) {
        _userMessage.value = message
    }

    /**
     * Clear the current user message
     */
    fun clearUserMessage() {
        _userMessage.value = null
    }

    /**
     * Update a macro's content
     */
    fun updateMacro(macroId: Int, content: String) {
        val currentState = _macroState.value
        val updatedMacros = currentState.macros.map { macro ->
            if (macro.id == macroId) {
                macro.copy(content = content, isModified = true)
            } else {
                macro
            }
        }

        val modifiedIds = currentState.modifiedMacroIds + macroId

        _macroState.value = currentState.copy(
            macros = updatedMacros,
            modifiedMacroIds = modifiedIds
        )

        Log.d(TAG, "Updated macro $macroId with content: ${content.take(50)}...")
    }

    /**
     * Get modified macros count
     */
    fun getModifiedMacrosCount(): Int {
        return _macroState.value.modifiedMacroIds.size
    }

    /**
     * Reset macro modifications (mark as synced)
     */
    private fun resetMacroModifications() {
        val currentState = _macroState.value
        val resetMacros = currentState.macros.map { macro ->
            macro.copy(isModified = false)
        }

        _macroState.value = currentState.copy(
            macros = resetMacros,
            modifiedMacroIds = emptySet()
        )

        Log.d(TAG, "Reset macro modifications")
    }

    /**
     * Load macros from device (placeholder for future BLE implementation)
     */
    /**
     * Load macros from device - this will be called when BLE connection provides macro data
     */
    private fun loadMacrosFromDevice() {
        // This function will be triggered by the BLE connection process
        // The actual macro loading happens in the BLE service during connection
        // We just need to update our state when the data arrives
        Log.d(TAG, "Macro loading initiated - will be handled by BLE service during connection")
    }

    /**
     * Update macro state with data from BLE service
     */
    fun updateMacrosFromBle(macroData: Map<Int, String>) {
        val updatedMacros = (0..31).map { macroId ->
            Macro(
                id = macroId,
                content = macroData[macroId] ?: "",
                isModified = false
            )
        }

        _macroState.value = _macroState.value.copy(
            macros = updatedMacros,
            modifiedMacroIds = emptySet(),
            isLoaded = true
        )

        Log.d(TAG, "Updated macro state with ${macroData.size} macros from BLE")
    }

    /**
     * Send macro updates to device (placeholder for future BLE implementation)
     */
    private fun sendMacroUpdates() {
        val modifiedMacros = _macroState.value.macros.filter { it.isModified }
        if (modifiedMacros.isEmpty()) {
            Log.d(TAG, "No modified macros to send")
            return
        }

        Log.d(TAG, "Sending ${modifiedMacros.size} modified macros to device...")

        // Create a map of macro ID to content for modified macros
        val macroUpdates = modifiedMacros.associate { it.id to it.content }

        // Send macro updates via BLE
        bleService.sendMacroUpdates(macroUpdates)

        // Reset modifications as the sync is now handled by BLE service
        resetMacroModifications()

        Log.d(TAG, "Macro sync completed - sent to BLE service")
    }
}