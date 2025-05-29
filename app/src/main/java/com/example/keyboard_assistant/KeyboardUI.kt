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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.geometry.center
import androidx.compose.runtime.derivedStateOf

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

    // State for auto-hide functionality
    var isScrollbarVisible by remember { mutableStateOf(false) }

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

                                    // KeyView now uses layer index directly instead of layer name
                                    KeyView(
                                        key = key,
                                        currentLayerIndex = currentLayer,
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
                isVisible = isScrollbarVisible,
                onVisibilityChange = { isScrollbarVisible = it },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(48.dp)
            )
        }
    }
}

/**
 * Layer selector with enhanced auto-hide scrollbar
 */
@Composable
fun LayerSelector(
    currentLayer: Int,
    totalLayers: Int,
    onLayerChange: (Int) -> Unit,
    isVisible: Boolean,
    onVisibilityChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    // Animation for auto-hide scrollbar (not the indicator)
    val scrollbarAlpha by animateFloatAsState(
        targetValue = if (isVisible) 0.5f else 0f,
        animationSpec = tween(durationMillis = 500),
        label = "scrollbar_alpha"
    )

    // Auto-hide timer with restart capability
    var timerKey by remember { mutableStateOf(0) }

    LaunchedEffect(isVisible, timerKey) {
        if (isVisible) {
            kotlinx.coroutines.delay(1000) // Hide after 1 seconds
            onVisibilityChange(false)
        }
    }

    // Show scrollbar when there are multiple layers
    if (totalLayers > 1) {
        Box(modifier = modifier) {
            // Full scrollbar background with transparency (only when visible) - positioned behind indicator
            if (scrollbarAlpha > 0f) {
                Column(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(48.dp)
                        .align(Alignment.CenterEnd)
                        .background(
                            MaterialTheme.colorScheme.surface.copy(alpha = scrollbarAlpha),
                            shape = MaterialTheme.shapes.medium
                        )
                        .padding(top = 6.dp, bottom = 6.dp, start = 6.dp, end = 6.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.Top
                ) {
                    // Space to align with the always-visible indicator
                    Spacer(modifier = Modifier.height(12.dp)) // Match the padding of the always-visible indicator

                    // Spacer to position the layer selection below the always-visible indicator
                    Spacer(modifier = Modifier.height(27.dp)) // Height of the always-visible indicator

                    Spacer(modifier = Modifier.height(12.dp)) // Additional spacing

                    // Vertical slider for layer selection
                    BoxWithConstraints(
                        modifier = Modifier
                            .weight(1f)
                            .width(27.dp)
                    ) {
                        val maxHeight = this.maxHeight

                        Column(
                            modifier = Modifier.fillMaxHeight(),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            for (i in totalLayers - 1 downTo 0) {
                                Box(
                                    modifier = Modifier
                                        .size(width = 27.dp, height = maxHeight / totalLayers)
                                        .clickable {
                                            onLayerChange(i)
                                            onVisibilityChange(true) // Show scrollbar when interacting
                                            timerKey++ // Restart the timer
                                        }
                                        .background(
                                            if (i == currentLayer)
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                                            else
                                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                            shape = MaterialTheme.shapes.small
                                        )
                                        .padding(4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "$i",
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontWeight = if (i == currentLayer) FontWeight.Bold else FontWeight.Normal
                                        ),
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

            // Always visible layer indicator with 50% transparency and 75% size - positioned in front
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 9.dp, end = 6.dp)
                    .size(27.dp) // 75% of original 36.dp
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        // Show full scrollbar when indicator is tapped
                        onVisibilityChange(true)
                        timerKey++ // Restart the timer
                    },
                contentAlignment = Alignment.Center
            ) {
                // Dark circular background with 50% transparency
                Canvas(
                    modifier = Modifier.fillMaxSize()
                ) {
                    val center = size.center
                    val radius = size.minDimension / 2

                    // Draw dark background circle with 50% transparency
                    drawCircle(
                        color = androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.5f),
                        radius = radius,
                        center = center
                    )

                    // Draw white stroke with 50% transparency
                    drawCircle(
                        color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.5f),
                        radius = radius,
                        center = center,
                        style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round)
                    )
                }

                // White text on top with 50% transparency
                Text(
                    text = "$currentLayer",
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = FontWeight.Bold,
                        color = Color.White.copy(alpha = 0.5f)
                    ),
                    textAlign = TextAlign.Center
                )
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
    currentLayerIndex: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Get the display label for current layer using layer index
    val keyCode = key.layerCodes[currentLayerIndex]

    // Log missing keyCode for debugging
    if (keyCode == null) {
        android.util.Log.w("KeyView",
            "KeyCode not found for layer $currentLayerIndex at position (${key.row}, ${key.column}). " +
            "Available layers: ${key.layerCodes.keys.joinToString(", ", "[", "]")}")
    }

    val actualKeyCode = keyCode ?: ""
    val label = key.displayLabels[currentLayerIndex] ?: actualKeyCode

    // Determine key color based on function type (BS, MT, LT, etc.)
    val keyFunction = actualKeyCode.split(" ").firstOrNull() ?: ""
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
    keyboardLayout: KeyboardLayout?,
    totalLayers: Int,
    currentLayer: Int = 0,
    onDismiss: () -> Unit,
    onUpdateKey: (KeyboardKey, Int, String) -> Unit
) {
    var selectedLayerIndex by remember { mutableStateOf(currentLayer) }

    // Store the current keycode for editing
    var currentKeycode by remember {
        mutableStateOf(key.layerCodes[selectedLayerIndex] ?: "")
    }

    // Parse the current keycode into components (type and arguments)
    var keycodeType by remember { mutableStateOf("") }
    var keycodeArgs by remember { mutableStateOf(listOf<String>()) }

    // Get available keycode types from the KeycodeParser
    val keycodeTypes = KeycodeParser.getKeycodeTypes()

    // Only show this dialog when keycode data is initialized
    val isKeycodeDataInitialized = KeycodeParser.isInitialized()

    // Initialize keycode components from current value
    LaunchedEffect(key, selectedLayerIndex) {
        val code = key.layerCodes[selectedLayerIndex] ?: ""
        currentKeycode = code

        // Parse the keycode using the parser
        val (type, args) = KeycodeParser.parseKeycode(code)
        keycodeType = type
        keycodeArgs = args
        // No immediate update here, as this is an initial load
    }

    // Function to update the current keycode based on type and args
    val updateCurrentKeycode = {
        val newKeycode = if (keycodeArgs.isEmpty()) {
            keycodeType
        } else {
            "$keycodeType ${keycodeArgs.joinToString(" ")}"
        }
        currentKeycode = newKeycode
        // Immediately call onUpdateKey when the keycode is internally updated
        onUpdateKey(key, selectedLayerIndex, newKeycode)
    }

    Dialog(
        onDismissRequest = onDismiss
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.618f)
        ) {
            Column(
                modifier = Modifier
                    .padding(12.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Configure Key at Row ${key.row}, Column ${key.column}",
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(bottom = 12.dp)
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
                            .padding(bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Layer: ",
                            style = MaterialTheme.typography.bodyMedium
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
                                modifier = Modifier.padding(horizontal = 2.dp),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Text("$i", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    // Current keycode preview
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp)
                    ) {
                        Text(
                            text = "Current Keycode",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                        Text(
                            text = currentKeycode,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    shape = MaterialTheme.shapes.small
                                )
                                .padding(12.dp)
                        )
                    }

                    // Keycode type selector with dropdown menu
                    var typeExpanded by remember { mutableStateOf(false) }
                    val availableKeycodeTypes = keycodeTypes // Use all types

                    ExposedDropdownMenuBox(
                        expanded = typeExpanded,
                        onExpandedChange = { typeExpanded = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp)
                    ) {
                        OutlinedTextField(
                            value = keycodeType,
                            onValueChange = { }, // Read-only
                            label = { Text("Keycode Type") },
                            readOnly = true,
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = typeExpanded) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor()
                        )

                        ExposedDropdownMenu(
                            expanded = typeExpanded,
                            onDismissRequest = { typeExpanded = false },
                            modifier = Modifier.heightIn(max = 300.dp)
                        ) {
                            // Options
                            availableKeycodeTypes.forEach { type -> // Use availableKeycodeTypes
                                DropdownMenuItem(
                                    text = { Text(type) },
                                    onClick = {
                                        keycodeType = type

                                        val requiredArgTypes = KeycodeParser.getArgTypesForKeycode(type)
                                        keycodeArgs = requiredArgTypes.map { argType ->
                                            val options = KeycodeParser.getOptionsForArgType(argType)
                                            options.firstOrNull() ?: ""
                                        }

                                        updateCurrentKeycode()
                                        typeExpanded = false
                                    },
                                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                )
                            }
                        }
                    }

                    // Get the argument types needed for the selected keycode type
                    val argTypes = KeycodeParser.getArgTypesForKeycode(keycodeType)

                    // Arguments UI based on keycode type
                    if (argTypes.isNotEmpty()) {
                        // Make sure we have enough args for all arg types
                        while (keycodeArgs.size < argTypes.size) {
                            val argType = argTypes[keycodeArgs.size]
                            val options = KeycodeParser.getOptionsForArgType(argType)
                            val defaultArg = options.firstOrNull() ?: ""
                            keycodeArgs = keycodeArgs + defaultArg
                            // If we add a default arg, we should update the keycode
                            if (argTypes.size == keycodeArgs.size) { // Update only when all default args are set
                                updateCurrentKeycode()
                            }
                        }

                        // UI for each argument type
                        argTypes.forEachIndexed { index, argType ->
                            val currentArg = if (index < keycodeArgs.size) keycodeArgs[index] else ""

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 6.dp)
                            ) {
                                when (argType) {
                                    "basic_code" -> {
                                        val basicKeycodes = KeycodeParser.getBasicKeycodes()
                                        var expanded by remember { mutableStateOf(false) }

                                        ExposedDropdownMenuBox(
                                            expanded = expanded,
                                            onExpandedChange = { expanded = it },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            OutlinedTextField(
                                                value = currentArg, // Display the actual selected argument
                                                onValueChange = { }, // Read-only
                                                label = { Text("Basic Keycode") },
                                                readOnly = true,
                                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .menuAnchor()
                                            )

                                            ExposedDropdownMenu(
                                                expanded = expanded,
                                                onDismissRequest = { expanded = false },
                                                modifier = Modifier.heightIn(max = 300.dp)
                                            ) {
                                                // Options
                                                basicKeycodes.forEach { option ->
                                                    DropdownMenuItem(
                                                        text = { Text(option) },
                                                        onClick = {
                                                            val newArgs = keycodeArgs.toMutableList()
                                                            if (index < newArgs.size) {
                                                                newArgs[index] = option
                                                            } else {
                                                                newArgs.add(option)
                                                            }
                                                            keycodeArgs = newArgs
                                                            updateCurrentKeycode()
                                                            expanded = false
                                                        },
                                                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    "mod_bits" -> {
                                        // Modifier bits are special - they can be combined with |
                                        val modBits = KeycodeParser.getModBits()

                                        // Current selected mods
                                        var selectedMods by remember { mutableStateOf(currentArg.split("|").filter { it.isNotEmpty() }.toSet()) }

                                        Text(
                                            text = "Selected: ${selectedMods.joinToString(" | ")}",
                                            modifier = Modifier.padding(bottom = 8.dp)
                                        )

                                        // Use a dropdown menu for mod selection
                                        var expanded by remember { mutableStateOf(false) }

                                        ExposedDropdownMenuBox(
                                            expanded = expanded,
                                            onExpandedChange = { expanded = it },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            OutlinedTextField(
                                                value = selectedMods.joinToString(" | "),
                                                onValueChange = {}, // Read-only
                                                label = { Text("Modifier Bits") },
                                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .menuAnchor()
                                            )

                                            ExposedDropdownMenu(
                                                expanded = expanded,
                                                onDismissRequest = { expanded = false },
                                                modifier = Modifier.heightIn(max = 300.dp)
                                            ) {
                                                modBits.forEach { mod ->
                                                    DropdownMenuItem(
                                                        text = {
                                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                                Text(mod)
                                                                if (selectedMods.contains(mod)) {
                                                                    Spacer(Modifier.weight(1f))
                                                                    Text("✓", color = MaterialTheme.colorScheme.primary)
                                                                }
                                                            }
                                                        },
                                                        onClick = {
                                                            val newSelectedMods = selectedMods.toMutableSet()
                                                            if (newSelectedMods.contains(mod)) {
                                                                newSelectedMods.remove(mod)
                                                            } else {
                                                                newSelectedMods.add(mod)
                                                            }
                                                            selectedMods = newSelectedMods

                                                            // Update keycodeArgs and then the main keycode
                                                            val newArgs = keycodeArgs.toMutableList()
                                                            if (index < newArgs.size) {
                                                                newArgs[index] = selectedMods.joinToString("|")
                                                            } else {
                                                                newArgs.add(selectedMods.joinToString("|"))
                                                            }
                                                            keycodeArgs = newArgs
                                                            updateCurrentKeycode() // This will now call onUpdateKey
                                                            // Do not close dropdown on item click for multi-select
                                                        }
                                                    )
                                                }
                                                // Add a "Done" button to close the multi-select dropdown
                                                DropdownMenuItem(
                                                    text = { Text("Done", textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
                                                    onClick = {
                                                        expanded = false
                                                        // Ensure final update when "Done" is clicked
                                                        val finalModString = selectedMods.joinToString("|")
                                                        val newArgs = keycodeArgs.toMutableList()
                                                        if (index < newArgs.size) {
                                                            newArgs[index] = finalModString
                                                        } else {
                                                            newArgs.add(finalModString)
                                                        }
                                                        keycodeArgs = newArgs
                                                        updateCurrentKeycode()
                                                    },
                                                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                                )
                                            }
                                        }
                                    }
                                    "layer_num" -> {
                                        val layerOptions = (0 until totalLayers).map { it.toString() }
                                        var expanded by remember { mutableStateOf(false) }

                                        ExposedDropdownMenuBox(
                                            expanded = expanded,
                                            onExpandedChange = { expanded = it },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            OutlinedTextField(
                                                value = currentArg,
                                                onValueChange = {}, // Read-only
                                                readOnly = true,
                                                label = { Text("Layer Number") },
                                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .menuAnchor()
                                            )
                                            ExposedDropdownMenu(
                                                expanded = expanded,
                                                onDismissRequest = { expanded = false },
                                                modifier = Modifier.heightIn(max = 300.dp)
                                            ) {
                                                layerOptions.forEach { option ->
                                                    DropdownMenuItem(
                                                        text = { Text(option) },
                                                        onClick = {
                                                            val newArgs = keycodeArgs.toMutableList()
                                                            if (index < newArgs.size) {
                                                                newArgs[index] = option
                                                            } else {
                                                                newArgs.add(option)
                                                            }
                                                            keycodeArgs = newArgs
                                                            updateCurrentKeycode() // This will now call onUpdateKey
                                                            expanded = false
                                                        },
                                                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    "macro_code" -> {
                                        val macros = KeycodeParser.getMacros()
                                        var expanded by remember { mutableStateOf(false) }

                                        ExposedDropdownMenuBox(
                                            expanded = expanded,
                                            onExpandedChange = { expanded = it },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            OutlinedTextField(
                                                value = currentArg, // Display the actual selected argument
                                                onValueChange = { },
                                                readOnly = true,
                                                label = { Text("Macro") },
                                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .menuAnchor()
                                            )

                                            ExposedDropdownMenu(
                                                expanded = expanded,
                                                onDismissRequest = { expanded = false },
                                                modifier = Modifier.heightIn(max = 300.dp)
                                            ) {
                                                // Options
                                                macros.forEach { option ->
                                                    DropdownMenuItem(
                                                        text = { Text(option) },
                                                        onClick = {
                                                            val newArgs = keycodeArgs.toMutableList()
                                                            if (index < newArgs.size) {
                                                                newArgs[index] = option
                                                            } else {
                                                                newArgs.add(option)
                                                            }
                                                            keycodeArgs = newArgs
                                                            updateCurrentKeycode()
                                                            expanded = false
                                                        },
                                                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    "function_key_code" -> {
                                        val functionKeys = KeycodeParser.getFunctionKeys()
                                        var expanded by remember { mutableStateOf(false) }

                                        ExposedDropdownMenuBox(
                                            expanded = expanded,
                                            onExpandedChange = { expanded = it },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            OutlinedTextField(
                                                value = currentArg,
                                                onValueChange = { },
                                                readOnly = true,
                                                label = { Text("Function Key") },
                                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .menuAnchor()
                                            )

                                            ExposedDropdownMenu(
                                                expanded = expanded,
                                                onDismissRequest = { expanded = false },
                                                modifier = Modifier.heightIn(max = 300.dp)
                                            ) {
                                                // Options
                                                functionKeys.forEach { option ->
                                                    DropdownMenuItem(
                                                        text = { Text(option) },
                                                        onClick = {
                                                            val newArgs = keycodeArgs.toMutableList()
                                                            if (index < newArgs.size) {
                                                                newArgs[index] = option
                                                            } else {
                                                                newArgs.add(option)
                                                            }
                                                            keycodeArgs = newArgs
                                                            updateCurrentKeycode()
                                                            expanded = false
                                                        },
                                                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    else -> { // Generic argument type
                                        val options = KeycodeParser.getOptionsForArgType(argType)
                                        var expanded by remember { mutableStateOf(false) }

                                        ExposedDropdownMenuBox(
                                            expanded = expanded,
                                            onExpandedChange = { expanded = it },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            OutlinedTextField(
                                                value = currentArg,
                                                onValueChange = { },
                                                readOnly = true,
                                                label = { Text("Value for $argType") },
                                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .menuAnchor()
                                            )

                                            ExposedDropdownMenu(
                                                expanded = expanded,
                                                onDismissRequest = { expanded = false },
                                                modifier = Modifier.heightIn(max = 300.dp)
                                            ) {
                                                if (options.isNotEmpty()) {
                                                    // Options
                                                    options.forEach { option ->
                                                        DropdownMenuItem(
                                                            text = { Text(option) },
                                                            onClick = {
                                                                val newArgs = keycodeArgs.toMutableList()
                                                                if (index < newArgs.size) {
                                                                    newArgs[index] = option
                                                                } else {
                                                                    newArgs.add(option)
                                                                }
                                                                keycodeArgs = newArgs
                                                                updateCurrentKeycode()
                                                                expanded = false
                                                            },
                                                            contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                                        )
                                                    }
                                                } else {
                                                    DropdownMenuItem(
                                                        text = { Text("No options available for $argType") },
                                                        onClick = { expanded = false },
                                                        enabled = false,
                                                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}