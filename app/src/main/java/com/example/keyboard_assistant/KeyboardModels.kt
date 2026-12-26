// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import androidx.compose.ui.graphics.Color
import org.json.JSONArray
import org.json.JSONObject

/**
 * Representation of a keyboard layout with rows and columns of keys
 */
data class KeyboardLayout(
    val rows: Int,
    val columns: Int,
    val keys: List<KeyboardKey>,
    val totalLayers: Int = 3, // Default to 3 layers, but can be configured
    val version: Int = 1, // Version number for tracking changes
    val layerNames: List<String> = List(totalLayers) { "$it" }, // Store original layer names in order without prefix
    val layerIndexToNameMap: Map<Int, String> = layerNames.mapIndexed { index, name -> index to name }.toMap(), // Mapping from layer index to layer name
    val keyboardName: String? = null // Physical keyboard layout name from "keyboard-name" field
) {
    /**
     * Get layer name by index
     */
    fun getLayerName(index: Int): String {
        return layerIndexToNameMap[index] ?: index.toString()
    }

    /**
     * Get layer index by name
     */
    fun getLayerIndex(name: String): Int? {
        return layerIndexToNameMap.entries.find { it.value == name }?.key
    }
}

/**
 * Representation of a single key on the keyboard
 */
data class KeyboardKey(
    val row: Int,
    val column: Int,
    val width: Float = 1.0f, // Standard key width is 1.0, wider keys like Space might be 2.0
    val height: Float = 1.0f, // Standard key height is 1.0, taller keys like Enter might be 2.0
    val layerCodes: Map<Int, String>, // Maps layer index to key code, using layer indices consistently
    val displayLabels: Map<Int, String> = emptyMap(), // Optional display labels, indexed by layer index
    val color: Color? = null, // Optional custom color
    val isModified: Boolean = false, // Flag to indicate this key has been modified locally
    val modifiedLayers: Set<Int> = emptySet() // Track which specific layer indices have been modified
)

/**
 * Represents the current sync status of the keyboard layout
 */
enum class SyncStatus {
    INIT,       // Initial state when app is first opened, no layout downloaded or changed
    NOT_SYNCED, // Layout downloaded but not yet synced with the keyboard
    SYNCING,    // Currently in the process of syncing
    SYNCED,     // Successfully synced with the keyboard
    ERROR       // Error occurred during sync
}

/**
 * Parser for converting the raw layout and keycodes data into a structured KeyboardLayout
 */
object KeyboardLayoutParser {

    /**
     * Parse layout and keycodes data into a structured keyboard layout
     * @return KeyboardLayout with keyboardName field set from "keyboard-name" field in JSON
     */
    fun parse(layoutData: String?, keycodesData: String?, totalLayers: Int = 3): KeyboardLayout? {
        if (layoutData.isNullOrEmpty() || keycodesData.isNullOrEmpty()) {
            android.util.Log.e("KeyboardLayoutParser", "Null or empty data provided: layoutData=${layoutData?.length ?: 0}, keycodesData=${keycodesData?.length ?: 0}")
            return null
        }

        try {
            // Log layout data sample for debugging
            val layoutSample = layoutData.take(100) + "..."
            android.util.Log.d("KeyboardLayoutParser", "Parsing layout data: $layoutSample")

            // Parse JSON layout data
            val layoutJson = JSONObject(layoutData)

            // Extract the physical keyboard layout name from "keyboard-name" field
            val physicalLayoutName = if (layoutJson.has("keyboard-name")) {
                layoutJson.getString("keyboard-name")
            } else {
                null
            }
            if (physicalLayoutName != null) {
                android.util.Log.d("KeyboardLayoutParser", "Found keyboard-name: $physicalLayoutName")
            } else {
                android.util.Log.w("KeyboardLayoutParser", "No keyboard-name field found in layout JSON")
            }

            // Check for version first
            val version = layoutJson.optInt("version", 1)
            android.util.Log.d("KeyboardLayoutParser", "Layout version: $version")

            // Check if layouts object exists
            if (!layoutJson.has("layouts")) {
                android.util.Log.e("KeyboardLayoutParser", "Layout data missing 'layouts' object")
                return null
            }

            val layoutsObj = layoutJson.getJSONObject("layouts")

            // Get all available layer names from the JSON
            val extractedLayerNames = mutableListOf<String>()
            val allLayerData = mutableListOf<Pair<String, JSONArray>>()

            val layerNamesIterator = layoutsObj.keys()
            while (layerNamesIterator.hasNext()) {
                val layerName = layerNamesIterator.next()
                val layerArray = layoutsObj.getJSONArray(layerName)
                extractedLayerNames.add(layerName)
                allLayerData.add(Pair(layerName, layerArray))
            }

            android.util.Log.d("KeyboardLayoutParser", "Found ${extractedLayerNames.size} layers: ${extractedLayerNames.joinToString()}")

            // Ensure we have at least totalLayers names by adding default names if needed
            while (extractedLayerNames.size < totalLayers) {
                val defaultName = "${extractedLayerNames.size}"
                extractedLayerNames.add(defaultName)
            }

            // Parse each layer's data with its name
            val namedLayerKeys = mutableMapOf<String, List<List<String>>>()

            for ((layerName, layerArray) in allLayerData) {
                val layerRows = mutableListOf<List<String>>()

                // Parse each row in the layer
                for (rowIndex in 0 until layerArray.length()) {
                    val rowArray = layerArray.getJSONArray(rowIndex)
                    val row = mutableListOf<String>()

                    // Parse each key in the row
                    for (colIndex in 0 until rowArray.length()) {
                        row.add(rowArray.getString(colIndex))
                    }

                    layerRows.add(row)
                }

                namedLayerKeys[layerName] = layerRows
            }

            // Parse keycode data
            try {
                val keycodesJson = JSONObject(keycodesData)

                // Check if "basic_code" exists as it's required
                if (!keycodesJson.has("basic_code")) {
                    android.util.Log.e("KeyboardLayoutParser", "Keycode data missing 'basic_code' array")
                    return null
                }

                // Extract quantum functions
                val quantumFuncts = parseQuantumFunctions(keycodesJson)

                // Create keyboard keys from the parsed layout
                val allKeys = mutableListOf<KeyboardKey>()

                if (namedLayerKeys.isNotEmpty()) {
                    // Get the first layer data to determine rows and columns
                    val firstLayer = namedLayerKeys.values.first()
                    val rows = firstLayer.size
                    val columns = firstLayer.maxOfOrNull { it.size } ?: 0

                    android.util.Log.d("KeyboardLayoutParser", "Creating keyboard with $rows rows and $columns columns")

                    for (rowIndex in 0 until rows) {
                        for (colIndex in 0 until columns) {
                            val layerCodesMap = mutableMapOf<Int, String>()
                            val displayLabelsMap = mutableMapOf<Int, String>()

                            // Get the key codes for this position across all layers
                            for ((layerName, layerData) in namedLayerKeys) {
                                if (rowIndex < layerData.size && colIndex < layerData[rowIndex].size) {
                                    val keyCode = layerData[rowIndex][colIndex]

                                    // Find the layer index for this layer name
                                    val layerIndex = extractedLayerNames.indexOf(layerName)
                                    if (layerIndex != -1) {
                                        layerCodesMap[layerIndex] = keyCode

                                        // Extract a display label from the key code
                                        val parts = keyCode.split(" ")
                                        val displayLabel = if (parts.size > 1) parts.last() else keyCode
                                        displayLabelsMap[layerIndex] = displayLabel
                                    }
                                }
                            }

                            // Create keys for all positions that have at least one layer defined
                            // Include "BS ____" keys so they appear as empty spaces in the layout
                            if (layerCodesMap.isNotEmpty()) {
                                allKeys.add(KeyboardKey(
                                    row = rowIndex,
                                    column = colIndex,
                                    layerCodes = layerCodesMap,
                                    displayLabels = displayLabelsMap
                                ))
                            }
                        }
                    }

                    android.util.Log.d("KeyboardLayoutParser", "Successfully created layout with ${allKeys.size} keys")

                    // Create the layer index to name mapping
                    val layerIndexToNameMap = extractedLayerNames.mapIndexed { index, name -> index to name }.toMap()

                    val keyboardLayout = KeyboardLayout(
                        rows = rows,
                        columns = columns,
                        keys = allKeys,
                        totalLayers = totalLayers,
                        version = version,
                        layerNames = extractedLayerNames,
                        layerIndexToNameMap = layerIndexToNameMap,
                        keyboardName = physicalLayoutName
                    )

                    return keyboardLayout
                } else {
                    android.util.Log.e("KeyboardLayoutParser", "No layer data found in layout")
                }
            } catch (e: Exception) {
                android.util.Log.e("KeyboardLayoutParser", "Error parsing keycode data: ${e.message}", e)
                return null
            }

            return null
        } catch (e: Exception) {
            android.util.Log.e("KeyboardLayoutParser", "Error parsing layout data: ${e.message}", e)
            e.printStackTrace()
            return null
        }
    }

    /**
     * Generate a JSON representation of the keyboard layout for syncing to the device
     */
    fun generateLayoutJson(layout: KeyboardLayout, onlyModifiedKeys: Boolean = true): String {
        val layoutJson = JSONObject()

        // Add version info - increment by 1 since we're making changes
        layoutJson.put("version", layout.version + 1)

        val changesObj = JSONObject()

        // Process each layer by its index, converting to layer name for JSON
        for (layerIndex in 0 until layout.totalLayers) {
            val layerName = layout.getLayerName(layerIndex)

            // Get the keys for this layer - only include keys that were actually modified in this specific layer
            val keysForLayer = if (onlyModifiedKeys) {
                layout.keys.filter {
                    it.isModified &&
                    it.layerCodes.containsKey(layerIndex) &&
                    it.modifiedLayers.contains(layerIndex)
                }
            } else {
                layout.keys.filter { it.layerCodes.containsKey(layerIndex) }
            }

            if (keysForLayer.isNotEmpty()) {
                val layerObj = JSONObject()
                val positions = JSONArray()
                val keycodes = JSONArray()

                // Process each key
                for (key in keysForLayer) {
                    // Calculate position using row * columns + column
                    val position = key.row * layout.columns + key.column
                    positions.put(position)

                    // Add the keycode using layer index
                    keycodes.put(key.layerCodes[layerIndex] ?: "")
                }

                layerObj.put("positions", positions)
                layerObj.put("keycodes", keycodes)

                // Use the layer name from the mapping for JSON output
                changesObj.put(layerName, layerObj)
            }
        }

        layoutJson.put("changes", changesObj)
        return layoutJson.toString()
    }

    private fun parseQuantumFunctions(keycodeJson: JSONObject): List<QuantumFunction> {
        try {
            val result = mutableListOf<QuantumFunction>()
            val functArray = keycodeJson.getJSONArray("quantum_functs")

            for (i in 0 until functArray.length()) {
                val functObj = functArray.getJSONObject(i)
                val desc = functObj.getString("desc")

                val argTypes = mutableListOf<String>()
                val argTypesArray = functObj.getJSONArray("arg_types")
                for (j in 0 until argTypesArray.length()) {
                    argTypes.add(argTypesArray.getString(j))
                }

                result.add(QuantumFunction(desc, argTypes))
            }

            return result
        } catch (e: Exception) {
            e.printStackTrace()
            return emptyList()
        }
    }

    /**
     * Merge two keyboard layouts, taking into account versions and modified keys
     */
    fun mergeLayouts(currentLayout: KeyboardLayout, newLayout: KeyboardLayout): KeyboardLayout {
        // If the new layout has a newer version, use it as the base
        val baseLayout = if (newLayout.version > currentLayout.version) newLayout else currentLayout
        val otherLayout = if (newLayout.version > currentLayout.version) currentLayout else newLayout

        // Create a map of current keys for easy lookup
        val keyMap = baseLayout.keys.associateBy { "${it.row}-${it.column}" }
        val updatedKeys = keyMap.toMutableMap()

        // Apply modified keys from the other layout if they exist
        for (key in otherLayout.keys) {
            val keyId = "${key.row}-${key.column}"
            if (key.isModified && updatedKeys.containsKey(keyId)) {
                // Need to merge the key's layer codes since they're now mapped by layer index
                val baseKey = updatedKeys[keyId]!!
                val mergedLayerCodes = baseKey.layerCodes.toMutableMap()

                // Add or override any modified layer codes from the other key
                key.layerCodes.forEach { (layerIndex, keyCode) ->
                    if (key.isModified) {
                        mergedLayerCodes[layerIndex] = keyCode
                    }
                }

                // Create a merged display labels map
                val mergedDisplayLabels = baseKey.displayLabels.toMutableMap()
                key.displayLabels.forEach { (layerIndex, label) ->
                    if (key.isModified) {
                        mergedDisplayLabels[layerIndex] = label
                    }
                }

                // Update with the merged key
                updatedKeys[keyId] = baseKey.copy(
                    layerCodes = mergedLayerCodes,
                    displayLabels = mergedDisplayLabels,
                    isModified = true
                )
            }
        }

        // Use layer names from the layout with the newer version
        // Or merge them if they have the same version
        val mergedLayerNames = if (newLayout.version > currentLayout.version) {
            newLayout.layerNames
        } else if (currentLayout.version > newLayout.version) {
            currentLayout.layerNames
        } else {
            // Same version, prefer non-default layer names from either layout
            val result = mutableListOf<String>()
            val maxLayers = maxOf(currentLayout.layerNames.size, newLayout.layerNames.size)

            for (i in 0 until maxLayers) {
                val currentName = currentLayout.layerNames.getOrNull(i) ?: "$i"
                val newName = newLayout.layerNames.getOrNull(i) ?: "$i"

                // Prefer non-default names
                result.add(when {
                    currentName != "$i" -> currentName
                    newName != "$i" -> newName
                    else -> currentName
                })
            }

            result
        }

        // Create the merged layout with the higher version number
        return KeyboardLayout(
            rows = baseLayout.rows,
            columns = baseLayout.columns,
            keys = updatedKeys.values.toList(),
            totalLayers = baseLayout.totalLayers,
            version = maxOf(currentLayout.version, newLayout.version),
            layerNames = mergedLayerNames,
            layerIndexToNameMap = mergedLayerNames.mapIndexed { index, name -> index to name }.toMap(),
            keyboardName = baseLayout.keyboardName ?: otherLayout.keyboardName
        )
    }
}

/**
 * Represents a quantum function definition from the keycode data
 */
data class QuantumFunction(
    val desc: String,
    val argTypes: List<String>
)

/**
 * Information about a discovered Bluetooth device
 */
data class BluetoothDeviceInfo(
    val device: android.bluetooth.BluetoothDevice,
    val name: String,
    val address: String,
    val bondState: Int
)

/**
 * Parser for extracting and managing keycode data from the raw BLE attribute
 */
object KeycodeParser {
    private var basicKeycodes = listOf<String>()
    private var modBits = listOf<String>()
    private var macros = listOf<String>()
    private var functionKeys = listOf<String>()
    private var quantumFunctions = listOf<QuantumFunction>()
    private var layerCount = 3

    /**
     * Parse the raw keycode data from BLE
     */
    fun parseKeycodeData(keycodesData: String?) {
        if (keycodesData.isNullOrEmpty()) {
            android.util.Log.e("KeycodeParser", "Null or empty keycode data provided")
            return
        }

        try {
            // Log sample for debugging
            val keycodesSample = keycodesData.take(100) + "..."
            android.util.Log.d("KeycodeParser", "Parsing keycode data: $keycodesSample")

            val keycodesJson = JSONObject(keycodesData)

            // Extract basic keycodes
            val basicCodesArray = keycodesJson.optJSONArray("basic_code")
            if (basicCodesArray != null) {
                basicKeycodes = List(basicCodesArray.length()) { i -> basicCodesArray.getString(i) }
                android.util.Log.d("KeycodeParser", "Parsed ${basicKeycodes.size} basic keycodes")
            } else {
                android.util.Log.e("KeycodeParser", "basic_code array not found in keycode data")
            }

            // Extract modifier bits
            val modBitsArray = keycodesJson.optJSONArray("mod_bits")
            if (modBitsArray != null) {
                modBits = List(modBitsArray.length()) { i -> modBitsArray.getString(i) }
                android.util.Log.d("KeycodeParser", "Parsed ${modBits.size} modifier bits")
            } else {
                android.util.Log.e("KeycodeParser", "mod_bits array not found in keycode data")
            }

            // Extract macro codes
            val macroCodesArray = keycodesJson.optJSONArray("macro_code")
            if (macroCodesArray != null) {
                macros = List(macroCodesArray.length()) { i -> macroCodesArray.getString(i) }
                android.util.Log.d("KeycodeParser", "Parsed ${macros.size} macro codes")
            } else {
                android.util.Log.e("KeycodeParser", "macro_code array not found in keycode data")
            }

            // Extract function key codes
            val functionKeyCodesArray = keycodesJson.optJSONArray("function_key_code")
            if (functionKeyCodesArray != null) {
                functionKeys = List(functionKeyCodesArray.length()) { i ->
                    functionKeyCodesArray.getString(i)
                }
                android.util.Log.d("KeycodeParser", "Parsed ${functionKeys.size} function key codes")
            } else {
                android.util.Log.e("KeycodeParser", "function_key_code array not found in keycode data")
            }

            // Extract layer count
            layerCount = keycodesJson.optInt("layer_num", 3)
            android.util.Log.d("KeycodeParser", "Layer count: $layerCount")

            // Extract quantum functions
            val functionsArray = keycodesJson.optJSONArray("quantum_functs")
            if (functionsArray != null) {
                quantumFunctions = List(functionsArray.length()) { i ->
                    val functionObj = functionsArray.getJSONObject(i)
                    val desc = functionObj.getString("desc")
                    val argTypesArray = functionObj.getJSONArray("arg_types")
                    val argTypes = List(argTypesArray.length()) { j ->
                        argTypesArray.getString(j)
                    }
                    QuantumFunction(desc, argTypes)
                }
                android.util.Log.d("KeycodeParser", "Parsed ${quantumFunctions.size} quantum functions")
            } else {
                android.util.Log.e("KeycodeParser", "quantum_functs array not found in keycode data")
            }

            android.util.Log.d("KeycodeParser", "Successfully parsed keycode data")
        } catch (e: Exception) {
            android.util.Log.e("KeycodeParser", "Error parsing keycode data: ${e.message}", e)
            e.printStackTrace()
        }
    }

    /**
     * Get all available keycode types from parsed data
     */
    fun getKeycodeTypes(): List<String> = quantumFunctions.map { it.desc }

    /**
     * Get the basic keycodes
     */
    fun getBasicKeycodes(): List<String> = basicKeycodes

    /**
     * Get modifier bits
     */
    fun getModBits(): List<String> = modBits

    /**
     * Get macros
     */
    fun getMacros(): List<String> = macros

    /**
     * Get function keys
     */
    fun getFunctionKeys(): List<String> = functionKeys

    /**
     * Get layer count
     */
    fun getLayerCount(): Int = layerCount

    /**
     * Get the argument types needed for a specific keycode type
     */
    fun getArgTypesForKeycode(keycodeType: String): List<String> {
        return quantumFunctions.firstOrNull { it.desc == keycodeType }?.argTypes ?: emptyList()
    }

    /**
     * Parse a keycode string into components (type and arguments)
     */
    fun parseKeycode(keycode: String): Pair<String, List<String>> {
        val parts = keycode.split(" ")
        if (parts.isEmpty()) return Pair("BS", listOf("____"))

        val type = parts.first()
        val args = if (parts.size > 1) parts.drop(1) else emptyList()

        return Pair(type, args)
    }

    /**
     * Get appropriate options for an argument type
     */
    fun getOptionsForArgType(argType: String): List<String> {
        return when (argType) {
            "basic_code" -> basicKeycodes
            "mod_bits" -> modBits
            "layer_num" -> List(layerCount) { it.toString() }
            "macro_code" -> macros
            "function_key_code" -> functionKeys
            else -> emptyList()
        }
    }

    /**
     * Check if the keycode data has been initialized
     */
    fun isInitialized(): Boolean {
        return basicKeycodes.isNotEmpty() && quantumFunctions.isNotEmpty()
    }
}

/**
 * Represents the state of the BLE connection and data
 * This serves as the source of truth for BleService
 */
sealed class BleConnectionState {
    // Initial disconnected state
    object Disconnected : BleConnectionState()

    // Scanning state with discovered devices
    data class Scanning(val devices: List<BluetoothDeviceInfo> = emptyList()) : BleConnectionState()

    // Connection in progress
    data class Connecting(val deviceAddress: String, val deviceName: String = "Unknown Device") : BleConnectionState()

    // Service discovery
    data class DiscoveringServices(val deviceAddress: String, val deviceName: String = "Unknown Device") : BleConnectionState()

    // Reading layout data
    data class ReadingLayoutData(val deviceAddress: String, val deviceName: String = "Unknown Device", val bytesRead: Int = 0) : BleConnectionState()

    // Reading keycode data
    data class ReadingKeycodeData(val deviceAddress: String, val deviceName: String = "Unknown Device", val bytesRead: Int = 0) : BleConnectionState()

    // Reading macro data
    data class ReadingMacroData(val deviceAddress: String, val deviceName: String = "Unknown Device", val bytesRead: Int = 0) : BleConnectionState()

    // Connected with data
    data class Connected(
        val deviceAddress: String,
        val deviceName: String = "Unknown Device",
        val layoutData: String?,
        val keycodesData: String?,
        val macroData: Map<Int, String> = emptyMap()
    ) : BleConnectionState()

    // Sending layout update
    data class UpdatingLayout(
        val deviceAddress: String,
        val deviceName: String = "Unknown Device",
        val currentChunk: Int,
        val totalChunks: Int
    ) : BleConnectionState()

    // Error state
    data class Error(val message: String) : BleConnectionState()

    // Extension function to get a user-friendly status string for the UI
    fun toStatusString(): String {
        return when (this) {
            is Disconnected -> "Disconnected"
            is Scanning -> "Scanning..."
            is Connecting -> "Connecting to $deviceName..."
            is DiscoveringServices -> "Discovering services on $deviceName..."
            is ReadingLayoutData -> "Reading layout data from $deviceName... (${bytesRead} bytes)"
            is ReadingKeycodeData -> "Reading keycode data from $deviceName... (${bytesRead} bytes)"
            is ReadingMacroData -> "Reading macro data from $deviceName... (${bytesRead} bytes)"
            is Connected -> "Connected to $deviceName"
            is UpdatingLayout -> "Updating layout on $deviceName (${currentChunk}/${totalChunks})..."
            is Error -> message
        }
    }

    // Extension function to determine if this state represents "data loaded"
    fun hasCompleteData(): Boolean {
        return this is Connected && layoutData != null && keycodesData != null
    }
}

/**
 * Wrapper for all the data needed by the MainViewModel regarding keyboard state
 */
data class KeyboardState(
    val bleConnectionState: BleConnectionState = BleConnectionState.Disconnected,
    val keyboardLayout: KeyboardLayout? = null,
    val syncStatus: SyncStatus = SyncStatus.INIT,
    val isModified: Boolean = false,
    val modifiedKeysCount: Int = 0
)

/**
 * Represents a saved keyboard layout configuration
 */
data class SavedLayout(
    val name: String,
    val keyboardName: String?, // The physical keyboard this layout is for
    val timestamp: Long,
    val keyboardLayout: KeyboardLayout
)

/**
 * Data for disconnect instructions dialog
 */
data class DisconnectInstructionsData(
    val deviceAddress: String,
    val deviceName: String
)

/**
 * Representation of a single macro
 */
data class Macro(
    val id: Int, // Macro ID (0-31)
    val content: String, // Macro content string
    val isModified: Boolean = false // Flag to indicate this macro has been modified locally
)

/**
 * Represents the state of all macros
 */
data class MacroState(
    val macros: List<Macro> = (0..31).map { Macro(id = it, content = "") }, // 32 macros by default
    val modifiedMacroIds: Set<Int> = emptySet(), // Track which macros have been modified
    val isLoaded: Boolean = false // Whether macros have been loaded from device
)

/**
 * Tab selection for the main UI
 */
enum class MainTab {
    KEYBOARD,
    MACROS,
    PASSWORDS
}