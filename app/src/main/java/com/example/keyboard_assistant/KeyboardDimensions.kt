// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import androidx.compose.ui.geometry.Offset
import org.json.JSONArray
import org.json.JSONObject

/**
 * Represents the physical dimensions and key layout of a keyboard
 */
data class KeyboardPhysicalLayout(
    val name: String,
    val dimensions: List<List<KeyDimension>>
)

/**
 * Represents the dimensions and position of a single key on the keyboard
 */
data class KeyDimension(
    val layoutPosition: Int, // Position in the layout matrix (row * columns + column)
    val corners: List<Offset> // Coordinates of the key's corners, relative to keyboard top-left
) {
    // Calculate the key's center position
    val center: Offset by lazy {
        val sumX = corners.fold(0f) { acc, offset -> acc + offset.x }
        val sumY = corners.fold(0f) { acc, offset -> acc + offset.y }
        Offset(sumX / corners.size, sumY / corners.size)
    }

    // Calculate width and height of the key (approximated from corners)
    val width: Float by lazy {
        val minX = corners.minOf { it.x }
        val maxX = corners.maxOf { it.x }
        maxX - minX
    }

    val height: Float by lazy {
        val minY = corners.minOf { it.y }
        val maxY = corners.maxOf { it.y }
        maxY - minY
    }
}

/**
 * Repository for keyboard physical layouts
 */
object KeyboardDimensionsRepository {
    private val layouts = mutableMapOf<String, KeyboardPhysicalLayout>()

    /**
     * Add or update a keyboard layout
     */
    fun addLayout(layout: KeyboardPhysicalLayout) {
        layouts[layout.name] = layout
    }

    /**
     * Get a keyboard layout by name
     */
    fun getLayout(name: String): KeyboardPhysicalLayout? {
        return layouts[name]
    }

    /**
     * Get a keyboard layout by name with fallback to default
     * This method first tries to find the exact match, then falls back to a default layout
     *
     * @param keyboardName The preferred keyboard name from BLE service
     * @param fallbackName Optional fallback keyboard name (defaults to "ninja-keyboard-v1")
     * @return The matching layout, fallback layout, or the first available layout
     */
    fun getLayoutWithFallback(keyboardName: String?, fallbackName: String = "ninja-keyboard-v1"): KeyboardPhysicalLayout? {
        return when {
            // First try the exact keyboard name match
            !keyboardName.isNullOrBlank() && layouts.containsKey(keyboardName) -> layouts[keyboardName]

            // Then try the fallback name
            layouts.containsKey(fallbackName) -> layouts[fallbackName]

            // Finally, if nothing else works, return the first available layout
            layouts.isNotEmpty() -> layouts.values.first()

            // No layouts available
            else -> null
        }
    }

    /**
     * Get all available layouts
     */
    fun getAllLayouts(): Map<String, KeyboardPhysicalLayout> {
        return layouts.toMap()
    }

    /**
     * Get all available layout names
     */
    fun getAvailableLayoutNames(): List<String> {
        return layouts.keys.toList().sorted()
    }

    /**
     * Check if a specific layout exists
     */
    fun hasLayout(name: String): Boolean {
        return layouts.containsKey(name)
    }

    /**
     * Parse JSON string into KeyboardPhysicalLayout
     *
     * The keyboard layout JSON uses units where 1 unit = height of a normal key
     * We convert this to dp units (scaleFactor dp per keyboard unit) during parsing
     * so KeyboardUI can work directly with dp values
     */
    fun parseLayoutFromJson(json: String): KeyboardPhysicalLayout? {
        return try {
            val jsonObject = JSONObject(json)
            val name = jsonObject.getString("name")
            val dimensionsArray = jsonObject.getJSONArray("dimensions")

            // Define scaling factor: 1 keyboard unit = 120f
            val scaleFactor = 120f

            // Parse dimensions array rows
            val dimensions = mutableListOf<List<KeyDimension>>()
            for (i in 0 until dimensionsArray.length()) {
                val rowArray = dimensionsArray.getJSONArray(i)
                val rowDimensions = mutableListOf<KeyDimension>()

                // Parse each key dimension in this row
                for (j in 0 until rowArray.length()) {
                    val keyObj = rowArray.getJSONObject(j)
                    val layoutPos = keyObj.getInt("layout-pos")
                    val cornersArray = keyObj.getJSONArray("corners")

                    // Parse corners array
                    val corners = mutableListOf<Offset>()
                    for (k in 0 until cornersArray.length()) {
                        val cornerArray = cornersArray.getJSONArray(k)
                        // Scale x and y coordinates by scaleFactor (scaleFactor dp per unit)
                        val x = cornerArray.getDouble(0).toFloat() * scaleFactor
                        val y = cornerArray.getDouble(1).toFloat() * scaleFactor
                        corners.add(Offset(x, y))
                    }

                    rowDimensions.add(KeyDimension(layoutPos, corners))
                }

                dimensions.add(rowDimensions)
            }

            KeyboardPhysicalLayout(name, dimensions)
        } catch (e: Exception) {
            android.util.Log.e("KeyboardDimensions", "Error parsing keyboard dimensions: ${e.message}", e)
            null
        }
    }
}
