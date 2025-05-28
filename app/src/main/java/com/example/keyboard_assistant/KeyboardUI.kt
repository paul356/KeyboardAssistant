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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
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
@OptIn(ExperimentalMaterial3Api::class)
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
    
    var editingLayerCodes = remember { 
        mutableMapOf<String, String>().apply {
            putAll(key.layerCodes)
        }
    }
    
    Dialog(
        onDismissRequest = onDismiss
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Configure Key at Row ${key.row}, Column ${key.column}",
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(bottom = 16.dp)
                )
                
                // Input fields for each layer - use layer names when possible
                for (i in 0 until totalLayers) {
                    // Get the layer name, or use the index as a string if not available
                    val layerName = if (i < layerNames.size) layerNames[i] else i.toString()
                    
                    OutlinedTextField(
                        value = editingLayerCodes[layerName] ?: "",
                        onValueChange = { editingLayerCodes[layerName] = it },
                        label = { Text("Layer $layerName Code") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        singleLine = true
                    )
                }
                
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    Button(onClick = onDismiss) {
                        Text("Cancel")
                    }
                    
                    Button(
                        onClick = {
                            // Update the key codes for each layer
                            // We need to convert between layer names and indices for the callback
                            editingLayerCodes.forEach { (layerName, code) ->
                                // Try to find the index of this layer name
                                val layerIndex = layerNames.indexOf(layerName)
                                if (layerIndex != -1) {
                                    onUpdateKey(key, layerIndex, code)
                                } else {
                                    // If layer name isn't in the list, try to parse it as an integer
                                    layerName.toIntOrNull()?.let { index ->
                                        onUpdateKey(key, index, code)
                                    }
                                }
                            }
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