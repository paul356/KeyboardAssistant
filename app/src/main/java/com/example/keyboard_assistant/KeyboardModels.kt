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
    val layerNames: List<String> = List(totalLayers) { "$it" } // Store original layer names in order without prefix
)

/**
 * Representation of a single key on the keyboard
 */
data class KeyboardKey(
    val row: Int,
    val column: Int,
    val width: Float = 1.0f, // Standard key width is 1.0, wider keys like Space might be 2.0
    val height: Float = 1.0f, // Standard key height is 1.0, taller keys like Enter might be 2.0
    val layerCodes: Map<String, String>, // Maps layer name to key code, using strings instead of integers
    val displayLabels: Map<String, String> = emptyMap(), // Optional display labels
    val color: Color? = null, // Optional custom color
    val isModified: Boolean = false // Flag to indicate this key has been modified locally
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
     */
    fun parse(layoutData: String?, keycodesData: String?, totalLayers: Int = 3): KeyboardLayout? {
        if (layoutData.isNullOrEmpty() || keycodesData.isNullOrEmpty()) {
            return null
        }

        try {
            // Parse JSON layout data
            val layoutJson = JSONObject(layoutData)
            val layoutsObj = layoutJson.getJSONObject("layouts")
            
            // Extract version if available
            val version = layoutJson.optInt("version", 1)
            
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
            val keycodesJson = JSONObject(keycodesData)
            val keycodesArray = keycodesJson.getJSONArray("keycodes")
            val keycodeList = mutableListOf<String>()
            for (i in 0 until keycodesArray.length()) {
                keycodeList.add(keycodesArray.getString(i))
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
                
                for (rowIndex in 0 until rows) {
                    for (colIndex in 0 until columns) {
                        val layerCodesMap = mutableMapOf<String, String>()
                        val displayLabelsMap = mutableMapOf<String, String>()
                        
                        // Get the key codes for this position across all layers
                        for ((layerName, layerData) in namedLayerKeys) {
                            if (rowIndex < layerData.size && colIndex < layerData[rowIndex].size) {
                                val keyCode = layerData[rowIndex][colIndex]
                                layerCodesMap[layerName] = keyCode
                                
                                // Extract a display label from the key code
                                // Remove the command prefix (like "BS " or "MT ") and keep only the key name
                                val parts = keyCode.split(" ")
                                val displayLabel = if (parts.size > 1) parts.last() else keyCode
                                displayLabelsMap[layerName] = displayLabel
                            }
                        }
                        
                        // Only create keys that have at least one layer defined
                        if (layerCodesMap.isNotEmpty() && layerCodesMap.values.any { it != "BS ____" }) {
                            allKeys.add(KeyboardKey(
                                row = rowIndex,
                                column = colIndex,
                                layerCodes = layerCodesMap,
                                displayLabels = displayLabelsMap
                            ))
                        }
                    }
                }
                
                return KeyboardLayout(
                    rows = rows,
                    columns = columns,
                    keys = allKeys,
                    totalLayers = totalLayers,
                    version = version,
                    layerNames = extractedLayerNames
                )
            }
            
            return null
        } catch (e: Exception) {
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
        
        // Process each layer by its name
        for (layerName in layout.layerNames) {
            // Get the keys for this layer (only modified keys if specified)
            val keysForLayer = if (onlyModifiedKeys) {
                layout.keys.filter { it.isModified && it.layerCodes.containsKey(layerName) }
            } else {
                layout.keys.filter { it.layerCodes.containsKey(layerName) }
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
                    
                    // Add the keycode
                    keycodes.put(key.layerCodes[layerName] ?: "")
                }
                
                layerObj.put("positions", positions)
                layerObj.put("keycodes", keycodes)
                
                // Use the actual layer name from the keyboard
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
                // Need to merge the key's layer codes since they're now mapped by layer name
                val baseKey = updatedKeys[keyId]!!
                val mergedLayerCodes = baseKey.layerCodes.toMutableMap()
                
                // Add or override any modified layer codes from the other key
                key.layerCodes.forEach { (layerName, keyCode) ->
                    if (key.isModified) {
                        mergedLayerCodes[layerName] = keyCode
                    }
                }
                
                // Create a merged display labels map
                val mergedDisplayLabels = baseKey.displayLabels.toMutableMap()
                key.displayLabels.forEach { (layerName, label) ->
                    if (key.isModified) {
                        mergedDisplayLabels[layerName] = label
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
            layerNames = mergedLayerNames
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