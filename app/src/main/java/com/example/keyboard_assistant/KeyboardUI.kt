package com.example.keyboard_assistant

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.foundation.layout.offset
import android.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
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
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.ripple
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.geometry.center
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.ui.platform.LocalDensity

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

    // Get physical layout if available from the keyboard layout's keyboardName field
    val physicalLayout = if (!keyboardLayout.keyboardName.isNullOrBlank()) {
        KeyboardDimensionsRepository.getLayout(keyboardLayout.keyboardName)
    } else {
        null
    }

    Column(modifier = modifier) {
        // Keyboard grid with horizontal scroll
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            // Scrollable keyboard layout with flingBehavior to stop at content boundary
            val scrollState = rememberScrollState()
            val flingBehavior = ScrollableDefaults.flingBehavior()

            // Check for available layouts and log for debugging
            val availableLayouts = KeyboardDimensionsRepository.getAllLayouts()
            android.util.Log.d("KeyboardUI", "Available layouts: ${availableLayouts.keys.joinToString()}")

            // Try different fallback strategies if the selected layout isn't available
            val actualPhysicalLayout = when {
                // First try the specified layout
                physicalLayout != null -> physicalLayout

                // Then try the common "ninjia-keyboard-v1" layout as fallback
                KeyboardDimensionsRepository.getLayout("ninjia-keyboard-v1") != null ->
                    KeyboardDimensionsRepository.getLayout("ninjia-keyboard-v1")

                // Finally, if there's any layout available, use the first one
                availableLayouts.isNotEmpty() -> availableLayouts.values.first()

                // No layouts available
                else -> null
            }

            android.util.Log.d("KeyboardUI", "Selected layout: ${actualPhysicalLayout?.name ?: "none"}")

            if (actualPhysicalLayout == null) {
                // Display an error message if no layout is available
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .padding(keyboardPadding),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No physical keyboard layout available.\nPlease check initialization of KeyboardDimensionsRepository.",
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            } else {
                // Render using physical layout dimensions
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .padding(keyboardPadding)
                ) {
                    // Use BoxWithConstraints to get the available width
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        val availableWidth = maxWidth

                        // Create a mapping system from layout positions to keys
                        val layoutPosToKeyMap = keyboardLayout.keys.associateBy {
                            it.row * keyboardLayout.columns + it.column
                        }

                        android.util.Log.d("KeyboardUI", "Created layoutPosToKeyMap with ${layoutPosToKeyMap.size} keys")
                        android.util.Log.d("KeyboardUI", "Physical layout has ${actualPhysicalLayout.dimensions.size} rows")
                        android.util.Log.d("KeyboardUI", "Logical layout has ${keyboardLayout.rows} rows and ${keyboardLayout.columns} columns")

                        // Find max X and Y coordinates to determine the scaling
                        val maxX = actualPhysicalLayout.dimensions.maxOf { row ->
                            row.maxOfOrNull { it.corners.maxOf { corner -> corner.x } } ?: 0f
                        }
                        val maxY = actualPhysicalLayout.dimensions.maxOf { row ->
                            row.maxOfOrNull { it.corners.maxOf { corner -> corner.y } } ?: 0f
                        }

                        // Log dimensions for debugging
                        android.util.Log.d("KeyboardUI", "Physical layout dimensions: maxX=$maxX, maxY=$maxY")

                        // Since KeyboardDimensions.parseLayoutFromJson now scales units to dp,
                        // we no longer need to apply the base unit conversion (60dp per unit)
                        // We just need to calculate a scale factor to fit the keyboard on the screen

                        // Get the width of the parent container in dp
                        val availableWidthInDp = availableWidth

                        // Calculate a fitting scale factor for the keyboard width with a bit of padding
                        // We want a number between 0.5 and 2 to avoid making the keyboard too small or too large
                        val scaleFactor = (availableWidthInDp.value / (maxX + 40f)) // Add 40 units for padding
                            .coerceIn(0.5f, 2f)

                        // Log the calculated scale factor
                        android.util.Log.d("KeyboardUI", "Using scaleFactor=$scaleFactor for keyboard rendering (availableWidth=$availableWidth)")

                        // Calculate exact dimensions needed for the keyboard
                        // maxX and maxY are already in dp units (scaled in parseLayoutFromJson)
                        val keyboardWidth = (maxX * scaleFactor).dp
                        val keyboardHeight = (maxY * scaleFactor).dp

                        // Calculate if we need horizontal scrolling at all
                        val needsScrolling = keyboardWidth > availableWidth

                        android.util.Log.d("KeyboardUI", "Keyboard dimensions: width=$keyboardWidth, height=$keyboardHeight, needsScrolling=$needsScrolling")
                        android.util.Log.d("KeyboardUI", "Available width: $availableWidth")
                        android.util.Log.d("KeyboardUI", "Scrollable container will have width: ${if (needsScrolling) availableWidth else keyboardWidth}")
                        android.util.Log.d("KeyboardUI", "Content inside will have width: $keyboardWidth")

                        // Wrap the content in a Box with horizontalScroll to make it properly scrollable
                        // Only enable scrolling if keyboard is wider than available space
                        if (needsScrolling) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .width(availableWidth)
                                    .clip(RectangleShape) // Force rectangular clipping
                                    .horizontalScroll(
                                        state = scrollState,
                                        flingBehavior = flingBehavior
                                    ),
                                    contentAlignment = Alignment.Center
                            ) {
                                // Content box with exact keyboard dimensions
                                Box(
                                    modifier = Modifier
                                        .width(keyboardWidth)
                                        .height(keyboardHeight)
                                ) {
                                    KeyboardContent(
                                        actualPhysicalLayout = actualPhysicalLayout,
                                        layoutPosToKeyMap = layoutPosToKeyMap,
                                        currentLayer = currentLayer,
                                        scaleFactor = scaleFactor,
                                        onKeyClick = onKeyClick
                                    )
                                }
                            }
                        } else {
                            // No scrolling needed - just show the keyboard directly
                            Box(
                                modifier = Modifier
                                    .width(keyboardWidth)
                                    .height(keyboardHeight),
                                    contentAlignment = Alignment.Center
                            ) {
                                KeyboardContent(
                                    actualPhysicalLayout = actualPhysicalLayout,
                                    layoutPosToKeyMap = layoutPosToKeyMap,
                                    currentLayer = currentLayer,
                                    scaleFactor = scaleFactor,
                                    onKeyClick = onKeyClick
                                )
                            }
                        }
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
        Box(modifier = modifier) {                // Full scrollbar background with modern glass effect
                if (scrollbarAlpha > 0f) {
                    Column(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(48.dp)
                            .align(Alignment.CenterEnd)
                            .background(
                                color = MaterialTheme.colorScheme.surface.copy(alpha = scrollbarAlpha * 0.8f),
                                shape = RoundedCornerShape(12.dp)
                            )
                            .border(
                                width = 1.dp,
                                color = MaterialTheme.colorScheme.outline.copy(alpha = scrollbarAlpha * 0.3f),
                                shape = RoundedCornerShape(12.dp)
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
                            modifier = Modifier
                                .fillMaxHeight()
                                .padding(vertical = 2.dp),
                            verticalArrangement = Arrangement.SpaceEvenly
                        ) {
                            for (i in totalLayers - 1 downTo 0) {
                                Box(
                                    modifier = Modifier
                                        .width(27.dp)
                                        .weight(1f)
                                        .clickable {
                                            onLayerChange(i)
                                            onVisibilityChange(true) // Show scrollbar when interacting
                                            timerKey++ // Restart the timer
                                        }
                                        .background(
                                            color = if (i == currentLayer) {
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)
                                            } else {
                                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                                            },
                                            shape = RoundedCornerShape(8.dp)
                                        )
                                        .border(
                                            width = if (i == currentLayer) 1.dp else 0.5.dp,
                                            color = if (i == currentLayer)
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                                            else
                                                MaterialTheme.colorScheme.outline.copy(alpha = 0.2f),
                                            shape = RoundedCornerShape(8.dp)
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

            // Always visible layer indicator with modern glass effect
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 9.dp, end = 6.dp)
                    .size(30.dp) // Slightly larger for better visibility
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(
                            bounded = true,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
                        )
                    ) {
                        // Show full scrollbar when indicator is tapped
                        onVisibilityChange(true)
                        timerKey++ // Restart the timer
                    },
                contentAlignment = Alignment.Center
            ) {
                // Simple circular background
                Canvas(
                    modifier = Modifier.fillMaxSize()
                ) {
                    val center = size.center
                    val radius = size.minDimension / 2

                    // Draw simple background circle
                    drawCircle(
                        color = Color(0xFF666666),
                        radius = radius,
                        center = center
                    )

                    // Draw simple border
                    drawCircle(
                        color = Color.White.copy(alpha = 0.3f),
                        radius = radius,
                        center = center,
                        style = Stroke(width = 1.dp.toPx())
                    )
                }

                // Simple text styling
                Text(
                    text = "$currentLayer",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        color = Color.White,
                        fontSize = 12.sp
                    ),
                    textAlign = TextAlign.Center
                )
            }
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

/**
 * Extension function to draw a key on the Canvas based on physical dimensions
 */
private fun DrawScope.drawKey(
    keyDimension: KeyDimension,
    key: KeyboardKey,
    currentLayer: Int,
    scaleFactor: Float
) {
    // Log key dimensions and scale factor for debugging
    // keyDimension values are already in dp units from parseLayoutFromJson
    val width = keyDimension.width
    val height = keyDimension.height
    android.util.Log.d("KeyboardUI", "Drawing key with dimensions width=$width, height=$height, scaleFactor=$scaleFactor")

    // Get the display label for current layer
    val keyCode = key.layerCodes[currentLayer] ?: ""
    val label = key.displayLabels[currentLayer] ?: keyCode

    // Simple key color system
    val keyFunction = keyCode.split(" ").firstOrNull() ?: ""
    val (keyColor, isSpecialKey) = when(keyFunction) {
        "BS" -> Pair(Color(0xFFF8F9FA), false) // Light gray for basic codes (same as regular keys)
        "MT" -> Pair(Color(0xFF1E88E5), true) // Blue for mod-tap
        "LT" -> Pair(Color(0xFF43A047), true) // Green for layer-tap
        "MO" -> Pair(Color(0xFF8E24AA), true) // Purple for momentary
        "TO" -> Pair(Color(0xFF7CB342), true) // Lime for toggle
        "FT" -> Pair(Color(0xFFF57C00), true) // Orange for feature
        else -> Pair(Color(0xFFFF9800), true) // Warning amber/orange for unknown key codes
    }

    // Create rounded corners for modern key appearance
    val cornerRadius = 8.dp.toPx()
    val keySpacing = 3.dp.toPx() // Increased spacing between keys for cleaner look

    // Calculate key bounds with spacing
    val minX = keyDimension.corners.minOf { it.x * scaleFactor }.dp.toPx() + keySpacing
    val maxX = keyDimension.corners.maxOf { it.x * scaleFactor }.dp.toPx() - keySpacing
    val minY = keyDimension.corners.minOf { it.y * scaleFactor }.dp.toPx() + keySpacing
    val maxY = keyDimension.corners.maxOf { it.y * scaleFactor }.dp.toPx() - keySpacing

    // Create rounded rectangle path
    val keyPath = Path()
    keyPath.addRoundRect(
        androidx.compose.ui.geometry.RoundRect(
            left = minX,
            top = minY,
            right = maxX,
            bottom = maxY,
            radiusX = cornerRadius,
            radiusY = cornerRadius
        )
    )

    // Simple shadow for depth
    val shadowPath = Path()
    shadowPath.addRoundRect(
        androidx.compose.ui.geometry.RoundRect(
            left = minX + 1.dp.toPx(),
            top = minY + 2.dp.toPx(),
            right = maxX + 1.dp.toPx(),
            bottom = maxY + 2.dp.toPx(),
            radiusX = cornerRadius,
            radiusY = cornerRadius
        )
    )

    // Draw shadow
    drawPath(
        path = shadowPath,
        color = Color.Black.copy(alpha = 0.1f),
        style = Fill
    )

    // Draw the main key with solid color
    drawPath(
        path = keyPath,
        color = keyColor,
        style = Fill
    )

    // Add subtle border
    drawPath(
        path = keyPath,
        color = Color(0xFFE2E8F0),
        style = Stroke(width = 1.dp.toPx())
    )

    // Calculate the center position for the label
    val centerXPx = (keyDimension.center.x * scaleFactor).dp.toPx()
    val centerYPx = (keyDimension.center.y * scaleFactor).dp.toPx()

    // Simple label drawing
    drawIntoCanvas { canvas ->
        // Get key dimensions for font sizing
        val keyWidthPx = (keyDimension.width * scaleFactor).dp.toPx()
        val keyHeightPx = (keyDimension.height * scaleFactor).dp.toPx()

        // Simple font sizing
        val baseFontSize = 16.sp.toPx()
        val minDimension = minOf(keyWidthPx, keyHeightPx)

        // Simple length adjustment
        val lengthAdjustment = when {
            label.length <= 2 -> 1.0f
            label.length <= 4 -> 0.8f
            else -> 0.6f
        }

        // Calculate final font size
        val fontSize = minOf(
            baseFontSize,
            minDimension * 0.4f * lengthAdjustment
        ).coerceAtLeast(10f)

        // Simple paint configuration
        val paint = Paint().apply {
            color = if (isSpecialKey) Color.White.toArgb() else Color(0xFF4A5568).toArgb()
            textSize = fontSize
            textAlign = Paint.Align.CENTER
            isAntiAlias = true
            typeface = android.graphics.Typeface.DEFAULT
        }

        // Calculate text positioning
        val textMetrics = Paint.FontMetrics()
        paint.getFontMetrics(textMetrics)
        val textHeight = textMetrics.descent - textMetrics.ascent
        val textOffset = textHeight / 2 - textMetrics.descent

        // Draw the text centered on the key
        canvas.nativeCanvas.drawText(
            label,
            centerXPx,
            centerYPx + textOffset,
            paint
        )
    }
}

/**
 * Composable that renders the keyboard content (Canvas + clickable overlays)
 */
@Composable
private fun KeyboardContent(
    actualPhysicalLayout: KeyboardPhysicalLayout,
    layoutPosToKeyMap: Map<Int, KeyboardKey>,
    currentLayer: Int,
    scaleFactor: Float,
    onKeyClick: (KeyboardKey) -> Unit
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val containerWidth = maxWidth
        val containerHeight = maxHeight

        // Draw the keyboard background with Canvas
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Transparent background to show phone's theme through the 3dp spacing
            drawRect(
                color = Color.Transparent,
                size = size
            )
        // For each row in the physical layout
        actualPhysicalLayout.dimensions.forEachIndexed { _, dimensionRow ->
            // For each key dimension in this row
            dimensionRow.forEach { keyDimension ->
                // Find the corresponding logical key using layoutPosToKeyMap
                val key = layoutPosToKeyMap[keyDimension.layoutPosition]

                if (key != null) {
                    // Draw the key at its physical position
                    drawKey(
                        keyDimension = keyDimension,
                        key = key,
                        currentLayer = currentLayer,
                        scaleFactor = scaleFactor
                    )
                } else {
                    // This indicates a bug - log error for investigation
                    android.util.Log.e("KeyboardUI", "BUG: No key found in layoutPosToKeyMap for layoutPosition=${keyDimension.layoutPosition}. " +
                        "This suggests a mismatch between physical layout and logical keyboard data.")
                }
            }
        }
    }

    // Now add clickable overlays for each key, but only for keys that are within visible bounds
    actualPhysicalLayout.dimensions.forEach { dimensionRow ->
        dimensionRow.forEach { keyDimension ->
            // Use layoutPosToKeyMap directly
            val key = layoutPosToKeyMap[keyDimension.layoutPosition]

            if (key != null) {
                // Calculate key position and bounds
                val keyLeftEdge = keyDimension.corners.minOf { it.x } * scaleFactor
                val keyRightEdge = keyDimension.corners.maxOf { it.x } * scaleFactor
                val keyWidth = keyDimension.width * scaleFactor
                val keyHeight = keyDimension.height * scaleFactor

                // Log key position for debugging
                android.util.Log.d("KeyboardUI", "Key at layoutPos=${keyDimension.layoutPosition}: leftEdge=${keyLeftEdge}dp, rightEdge=${keyRightEdge}dp, width=${keyWidth}dp")

                // Only render clickable overlay if the key is at least partially visible within the content bounds
                // We allow a small buffer for keys that might be partially visible
                val isVisible = keyLeftEdge < containerWidth.value && keyRightEdge > 0

                if (isVisible) {
                    val interactionSource = remember { MutableInteractionSource() }
                    val isPressed by interactionSource.collectIsPressedAsState()

                    // Animated scale for press feedback
                    val scale by animateFloatAsState(
                        targetValue = if (isPressed) 0.95f else 1f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessHigh
                        ),
                        label = "key_press_scale"
                    )

                    Box(
                        modifier = Modifier
                            .offset(
                                x = (keyDimension.corners.minOf { it.x } * scaleFactor).dp,
                                y = (keyDimension.corners.minOf { it.y } * scaleFactor).dp
                            )
                            .size(
                                width = keyWidth.dp,
                                height = keyHeight.dp
                            )
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                compositingStrategy = CompositingStrategy.Offscreen
                            }
                            .clickable(
                                interactionSource = interactionSource,
                                indication = ripple(
                                    bounded = true,
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                                )
                            ) {
                                android.util.Log.d("KeyboardUI", "Clicked key at layoutPosition=${keyDimension.layoutPosition}, row=${key.row}, col=${key.column}")

                                // Create a debug notification to track which key is being clicked
                                val currentLayerCode = key.layerCodes[currentLayer] ?: "none"
                                val currentLabel = key.displayLabels[currentLayer] ?: currentLayerCode

                                android.util.Log.d("KeyboardUI", "Current layer=$currentLayer, keycode=$currentLayerCode, label=$currentLabel")

                                // Pass the key to the click handler
                                onKeyClick(key)
                            }
                    )
            } else {
                // This indicates a bug - log error for investigation
                android.util.Log.e("KeyboardUI", "BUG: No key found in layoutPosToKeyMap for layoutPosition=${keyDimension.layoutPosition}. " +
                    "Physical key at center=(${keyDimension.center.x}, ${keyDimension.center.y}), " +
                    "size=${keyDimension.width}x${keyDimension.height}. " +
                    "This suggests a mismatch between physical layout and logical keyboard data.")
            }
        }
    }
}
}
}

/**
 * Macro manager UI for displaying and editing macros
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MacroManagerView(
    macroState: MacroState,
    onMacroUpdate: (Int, String) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Macro Manager",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            
            if (macroState.modifiedMacroIds.isNotEmpty()) {
                Text(
                    text = "${macroState.modifiedMacroIds.size} macro${if (macroState.modifiedMacroIds.size == 1) "" else "s"} modified",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 16.dp)
                )
            }
        }
        
        items(macroState.macros.size) { index ->
            val macro = macroState.macros[index]
            MacroItemView(
                macro = macro,
                onContentUpdate = { newContent ->
                    onMacroUpdate(macro.id, newContent)
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MacroItemView(
    macro: Macro,
    onContentUpdate: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (macro.isModified) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Macro ${macro.id}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                
                if (macro.isModified) {
                    Text(
                        text = "Modified",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .background(
                                MaterialTheme.colorScheme.primaryContainer,
                                RoundedCornerShape(8.dp)
                            )
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            
            Spacer(modifier = Modifier.height(8.dp))
            
            OutlinedTextField(
                value = macro.content,
                onValueChange = onContentUpdate,
                label = { Text("Macro Content") },
                placeholder = { Text("Enter macro string...") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 6,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = if (macro.isModified) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outline
                    }
                )
            )
        }
    }
}