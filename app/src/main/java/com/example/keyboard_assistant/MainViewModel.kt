package com.example.keyboard_assistant

import android.app.Application
import android.bluetooth.BluetoothDevice
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val bleService = BleService(application.applicationContext)
    
    // UI state for layout data
    private val _layoutData = MutableStateFlow<String?>(null)
    val layoutData = _layoutData.asStateFlow()
    
    // UI state for keycodes data
    private val _keycodesData = MutableStateFlow<String?>(null)
    val keycodesData = _keycodesData.asStateFlow()
    
    // Connection status
    private val _connectionStatus = MutableStateFlow("Disconnected")
    val connectionStatus = _connectionStatus.asStateFlow()
    
    // Scanning status
    private val _isScanning = MutableStateFlow(false)
    val isScanning = _isScanning.asStateFlow()
    
    // Discovered devices
    private val _discoveredDevices = MutableStateFlow<List<BluetoothDeviceInfo>>(emptyList())
    val discoveredDevices = _discoveredDevices.asStateFlow()
    
    init {
        viewModelScope.launch {
            bleService.layoutData.collectLatest { layoutValue ->
                _layoutData.value = layoutValue
            }
        }
        
        viewModelScope.launch {
            bleService.keycodesData.collectLatest { keycodesValue ->
                _keycodesData.value = keycodesValue
            }
        }
        
        viewModelScope.launch {
            bleService.connectionStatus.collectLatest { status ->
                _connectionStatus.value = status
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
        bleService.connectToDevice(deviceAddress)
    }
    
    fun disconnect() {
        bleService.disconnect()
        // Clear layout and keycodes data when disconnecting
        _layoutData.value = null
        _keycodesData.value = null
    }
    
    /**
     * Handle Bluetooth bond state changes from the BroadcastReceiver
     */
    fun handleBondStateChanged(device: BluetoothDevice?, state: Int) {
        device?.let {
            bleService.handleBondStateChanged(it, state)
        }
    }
    
    override fun onCleared() {
        super.onCleared()
        bleService.disconnect()
    }
}