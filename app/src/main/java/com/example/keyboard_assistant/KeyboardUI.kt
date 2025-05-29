package com.example.keyboard_assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.layout.ExperimentalLayoutApi

/**
 * Main component for displaying the keyboard layout
 */
@Composable
fun KeyboardLayoutView(
    keyboardLayout: KeyboardLayout?,
    currentLayer: Int,
    totalLayers: Int,
    onLayerChange: (Int) -> Unit,
    onKeyClick: (KeyboardKey) -> Unit,
    modifier: Modifier = Modifier
) {
    if (keyboardLayout == null) {
        // Show placeholder or loading state
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(300.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "No keyboard data available yet.\nConnect to a device to view the layout.",
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    // Constants for keyboard display
    val keySize = 60.dp
    val keySpacing = 4.dp
    val keyboardPadding = 8.dp

    Column(modifier = modifier) {
        // Keyboard grid with horizontal scroll
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            // Scrollable keyboard layout
            val scrollState = rememberScrollState()
            
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .horizontalScroll(scrollState)
                    .padding(keyboardPadding)
            ) {
                // Render keyboard by rows and columns
                Column {
                    // Group keys by row
                    val keysByRow = keyboardLayout.keys.groupBy { it.row }
                    
                    // For each row in the layout
                    for (rowIndex in 0 until keyboardLayout.rows) {
                        val rowKeys = keysByRow[rowIndex] ?: emptyList()
                        
                        // Create a row of keys
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(keySpacing)
                        ) {
                            // For each column in this row, find the key or show empty space
                            for (colIndex in 0 until keyboardLayout.columns) {
                                val key = rowKeys.find { it.column == colIndex }
                                
                                if (key != null) {
                                    // Calculate width based on key's width property
                                    val width = keySize * key.width + keySpacing * (key.width - 1)
                                    val height = keySize * key.height + keySpacing * (key.height - 1)
                                    
                                    KeyView(
                                        key = key,
                                        currentLayer = currentLayer,
                                        onClick = { onKeyClick(key) },
                                        modifier = Modifier.size(width = width, height = height)
                                    )
                                } else {
                                    // Empty space where there's no key
                                    Spacer(modifier = Modifier.size(keySize))
                                }
                            }
                        }
                        
                        Spacer(modifier = Modifier.height(keySpacing))
                    }
                }
            }
            
            // Scroll indicator/scrollbar on the right side (overlay)
            LayerSelector(
                currentLayer = currentLayer,
                totalLayers = totalLayers,
                onLayerChange = onLayerChange,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(36.dp)
            )
        }
    }
}

/**
 * Layer selector with scrollbar
 */
@Composable
fun LayerSelector(
    currentLayer: Int,
    totalLayers: Int,
    onLayerChange: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Layer indicator at the top
        Text(
            text = "Layer",
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        
        Text(
            text = currentLayer.toString(),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        
        Spacer(modifier = Modifier.height(8.dp))
        
        // Vertical slider for layer selection
        // Use a BoxWithConstraints to get the available height
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .width(32.dp)
        ) {
            val maxHeight = this.maxHeight
            
            Column(
                modifier = Modifier
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                for (i in totalLayers - 1 downTo 0) {
                    Box(
                        modifier = Modifier
                            .size(width = 32.dp, height = maxHeight / totalLayers)
                            .clickable { onLayerChange(i) }
                            .background(
                                if (i == currentLayer) 
                                    MaterialTheme.colorScheme.primary 
                                else 
                                    MaterialTheme.colorScheme.surfaceVariant
                            )
                            .padding(4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = i.toString(),
                            color = if (i == currentLayer) 
                                MaterialTheme.colorScheme.onPrimary 
                            else 
                                MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/**
 * Component for visualizing a single key
 */
@Composable
fun KeyView(
    key: KeyboardKey,
    currentLayer: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Convert the current layer integer to the layer name
    val currentLayerName = if (currentLayer < key.layerCodes.size) {
        key.layerCodes.keys.elementAtOrNull(currentLayer) ?: currentLayer.toString()
    } else {
        currentLayer.toString()
    }
    
    // Get the display label for current layer
    val label = key.displayLabels[currentLayerName] ?: key.layerCodes[currentLayerName]?.split(" ")?.lastOrNull() ?: "?"
    
    // Determine key color based on function type (BS, MT, LT, etc.)
    val keyFunction = key.layerCodes[currentLayerName]?.split(" ")?.firstOrNull() ?: ""
    val keyColor = when(keyFunction) {
        "BS" -> MaterialTheme.colorScheme.surface
        "MT" -> MaterialTheme.colorScheme.primaryContainer
        "TO" -> MaterialTheme.colorScheme.tertiaryContainer
        "FT" -> MaterialTheme.colorScheme.secondaryContainer
        else -> key.color ?: MaterialTheme.colorScheme.surface
    }
    
    Card(
        modifier = modifier
            .clickable { onClick() },
        colors = CardDefaults.cardColors(
            containerColor = keyColor,
        ),
        elevation = CardDefaults.cardElevation(
            defaultElevation = 4.dp
        )
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                maxLines = 1
            )
        }
    }
}

/**
 * Dialog for configuring a key's codes across all layers
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun KeyConfigDialog(
    key: KeyboardKey,
    totalLayers: Int,
    onDismiss: () -> Unit,
    onUpdateKey: (KeyboardKey, Int, String) -> Unit
) {
    // Get the layer names from the key, or create default names if empty
    val layerNames = if (key.layerCodes.isEmpty()) {
        List(totalLayers) { it.toString() }
    } else {
        key.layerCodes.keys.toList()
    }
    
    var selectedLayerIndex by remember { mutableStateOf(0) }
    val currentLayerName = if (selectedLayerIndex < layerNames.size) layerNames[selectedLayerIndex] else selectedLayerIndex.toString()
    
    // Store the current keycode for editing
    var currentKeycode by remember { 
        mutableStateOf(key.layerCodes[currentLayerName] ?: "")
    }
    
    // Parse the current keycode into components (type and arguments)
    var keycodeType by remember { mutableStateOf("") }
    var keycodeArgs by remember { mutableStateOf(listOf<String>()) }
    
    // Get available keycode types from the KeycodeParser
    val keycodeTypes = KeycodeParser.getKeycodeTypes()
    
    // Only show this dialog when keycode data is initialized
    val isKeycodeDataInitialized = KeycodeParser.isInitialized()
    
    // Initialize keycode components from current value
    LaunchedEffect(key, selectedLayerIndex, currentLayerName) {
        val code = key.layerCodes[currentLayerName] ?: ""
        currentKeycode = code
        
        // Parse the keycode using the parser
        val (type, args) = KeycodeParser.parseKeycode(code)
        keycodeType = type
        keycodeArgs = args
    }
    
    // Function to update the current keycode based on type and args
    val updateCurrentKeycode = {
        val newKeycode = if (keycodeArgs.isEmpty()) {
            keycodeType
        } else {
            "$keycodeType ${keycodeArgs.joinToString(" ")}"
        }
        currentKeycode = newKeycode
    }

    Dialog(
        onDismissRequest = onDismiss
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Configure Key at Row ${key.row}, Column ${key.column}",
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(bottom = 16.dp)
                )
                
                if (!isKeycodeDataInitialized) {
                    // Show a message if keycode data isn't loaded yet
                    Text(
                        text = "Waiting for keycode data from keyboard...",
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(16.dp)
                    )
                } else {
                    // Layer selector
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Layer: ",
                            style = MaterialTheme.typography.bodyLarge
                        )
                        
                        for (i in 0 until totalLayers) {
                            Button(
                                onClick = { 
                                    selectedLayerIndex = i 
                                },
                                colors = if (selectedLayerIndex == i) {
                                    ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.primary
                                    )
                                } else {
                                    ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                                    )
                                },
                                modifier = Modifier.padding(horizontal = 4.dp)
                            ) {
                                Text(i.toString())
                            }
                        }
                    }
                    
                    // Current keycode preview
                    OutlinedTextField(
                        value = currentKeycode,
                        onValueChange = { 
                            currentKeycode = it
                            
                            // Try to parse the new value
                            val (type, args) = KeycodeParser.parseKeycode(it)
                            keycodeType = type 
                            keycodeArgs = args
                        },
                        label = { Text("Current Keycode") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp)
                    )
                    
                    // Keycode type selector
                    Text(
                        text = "Keycode Type:",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .align(Alignment.Start)
                            .padding(bottom = 8.dp)
                    )
                    
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(keycodeTypes) { type ->
                            FilterChip(
                                selected = keycodeType == type,
                                onClick = { 
                                    keycodeType = type
                                    
                                    // Reset arguments based on the type's requirements
                                    val requiredArgTypes = KeycodeParser.getArgTypesForKeycode(type)
                                    
                                    // Initialize with default values for each arg type
                                    keycodeArgs = requiredArgTypes.map { argType ->
                                        val options = KeycodeParser.getOptionsForArgType(argType)
                                        options.firstOrNull() ?: ""
                                    }
                                    
                                    updateCurrentKeycode()
                                },
                                label = { Text(type) }
                            )
                        }
                    }
                    
                    // Get the argument types needed for the selected keycode type
                    val argTypes = KeycodeParser.getArgTypesForKeycode(keycodeType)
                    
                    // Arguments UI based on keycode type
                    if (argTypes.isNotEmpty()) {
                        Text(
                            text = "Keycode Arguments:",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .align(Alignment.Start)
                                .padding(bottom = 8.dp)
                        )
                        
                        // Make sure we have enough args for all arg types
                        while (keycodeArgs.size < argTypes.size) {
                            val argType = argTypes[keycodeArgs.size]
                            val options = KeycodeParser.getOptionsForArgType(argType)
                            keycodeArgs = keycodeArgs + (options.firstOrNull() ?: "")
                        }
                        
                        // UI for each argument type
                        argTypes.forEachIndexed { index, argType ->
                            val currentArg = if (index < keycodeArgs.size) keycodeArgs[index] else ""
                            
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 16.dp)
                            ) {
                                Text(
                                    text = "Argument ${index + 1}: $argType",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(bottom = 8.dp)
                                )
                                
                                when (argType) {
                                    "basic_code" -> {
                                        // Basic keycode selector
                                        val basicKeycodes = KeycodeParser.getBasicKeycodes()
                                        
                                        // Allow manual input for advanced users
                                        OutlinedTextField(
                                            value = currentArg,
                                            onValueChange = { 
                                                val newArgs = keycodeArgs.toMutableList()
                                                if (index < newArgs.size) {
                                                    newArgs[index] = it
                                                } else {
                                                    newArgs.add(it)
                                                }
                                                keycodeArgs = newArgs
                                                updateCurrentKeycode()
                                            },
                                            label = { Text("Basic Keycode") },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        
                                        // Show common options in a scrollable row
                                        Text(
                                            text = "Common Options:",
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.padding(vertical = 4.dp)
                                        )
                                        
                                        val commonKeycodes = basicKeycodes.take(20) // First 20 for common options
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            commonKeycodes.forEach { code ->
                                                FilterChip(
                                                    selected = currentArg == code,
                                                    onClick = { 
                                                        val newArgs = keycodeArgs.toMutableList()
                                                        if (index < newArgs.size) {
                                                            newArgs[index] = code
                                                        } else {
                                                            newArgs.add(code)
                                                        }
                                                        keycodeArgs = newArgs
                                                        updateCurrentKeycode()
                                                    },
                                                    label = { Text(code) }
                                                )
                                            }
                                        }
                                    }
                                    "mod_bits" -> {
                                        // Modifier bits are special - they can be combined with |
                                        val modBits = KeycodeParser.getModBits()
                                        
                                        // Current selected mods
                                        val selectedMods = currentArg.split("|")
                                        
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            modBits.forEach { mod ->
                                                FilterChip(
                                                    selected = selectedMods.contains(mod),
                                                    onClick = { 
                                                        // Toggle the modifier bit
                                                        val newSelectedMods = selectedMods.toMutableList()
                                                        
                                                        if (newSelectedMods.contains(mod)) {
                                                            newSelectedMods.remove(mod)
                                                        } else {
                                                            newSelectedMods.add(mod)
                                                        }
                                                        
                                                        val newArg = if (newSelectedMods.isEmpty()) {
                                                            modBits.firstOrNull() ?: ""
                                                        } else {
                                                            newSelectedMods.joinToString("|")
                                                        }
                                                        
                                                        val newArgs = keycodeArgs.toMutableList()
                                                        if (index < newArgs.size) {
                                                            newArgs[index] = newArg
                                                        } else {
                                                            newArgs.add(newArg)
                                                        }
                                                        keycodeArgs = newArgs
                                                        updateCurrentKeycode()
                                                    },
                                                    label = { Text(mod) }
                                                )
                                            }
                                        }
                                    }
                                    "layer_num" -> {
                                        // Layer number selector using chips
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            for (i in 0 until KeycodeParser.getLayerCount()) {
                                                FilterChip(
                                                    selected = currentArg == i.toString(),
                                                    onClick = {
                                                        val newArgs = keycodeArgs.toMutableList()
                                                        if (index < newArgs.size) {
                                                            newArgs[index] = i.toString()
                                                        } else {
                                                            newArgs.add(i.toString())
                                                        }
                                                        keycodeArgs = newArgs
                                                        updateCurrentKeycode()
                                                    },
                                                    label = { Text(i.toString()) }
                                                )
                                            }
                                        }
                                    }
                                    "macro_code" -> {
                                        // Macro code selector
                                        val macros = KeycodeParser.getMacros()
                                        
                                        OutlinedTextField(
                                            value = currentArg,
                                            onValueChange = { 
                                                val newArgs = keycodeArgs.toMutableList()
                                                if (index < newArgs.size) {
                                                    newArgs[index] = it
                                                } else {
                                                    newArgs.add(it)
                                                }
                                                keycodeArgs = newArgs
                                                updateCurrentKeycode()
                                            },
                                            label = { Text("Macro") },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        
                                        // Show grid of macros
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            macros.take(10).forEach { macro ->
                                                FilterChip(
                                                    selected = currentArg == macro,
                                                    onClick = { 
                                                        val newArgs = keycodeArgs.toMutableList()
                                                        if (index < newArgs.size) {
                                                            newArgs[index] = macro
                                                        } else {
                                                            newArgs.add(macro)
                                                        }
                                                        keycodeArgs = newArgs
                                                        updateCurrentKeycode()
                                                    },
                                                    label = { Text(macro) }
                                                )
                                            }
                                        }
                                    }
                                    "function_key_code" -> {
                                        // Function key selector
                                        val functionKeys = KeycodeParser.getFunctionKeys()
                                        
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            functionKeys.forEach { func ->
                                                FilterChip(
                                                    selected = currentArg == func,
                                                    onClick = { 
                                                        val newArgs = keycodeArgs.toMutableList()
                                                        if (index < newArgs.size) {
                                                            newArgs[index] = func
                                                        } else {
                                                            newArgs.add(func)
                                                        }
                                                        keycodeArgs = newArgs
                                                        updateCurrentKeycode()
                                                    },
                                                    label = { Text(func) }
                                                )
                                            }
                                        }
                                    }
                                    else -> {
                                        // Generic text input for unknown arg types
                                        OutlinedTextField(
                                            value = currentArg,
                                            onValueChange = { 
                                                val newArgs = keycodeArgs.toMutableList()
                                                if (index < newArgs.size) {
                                                    newArgs[index] = it
                                                } else {
                                                    newArgs.add(it)
                                                }
                                                keycodeArgs = newArgs
                                                updateCurrentKeycode()
                                            },
                                            label = { Text(argType) },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                }
                            }
                        }
                    }
                    
                    // Action buttons
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        Button(
                            onClick = onDismiss,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        ) {
                            Text("Cancel")
                        }
                        
                        Button(
                            onClick = {
                                // Update the key code for the current layer
                                onUpdateKey(key, selectedLayerIndex, currentKeycode)
                                onDismiss()
                            }
                        ) {
                            Text("Save")
                        }
                    }
                }
            }
        }
    }
}