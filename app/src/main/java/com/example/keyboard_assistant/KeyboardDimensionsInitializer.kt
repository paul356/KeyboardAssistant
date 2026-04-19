// SPDX-FileCopyrightText: 2026 panhao356@gmail.com
// SPDX-License-Identifier: GPL-3.0-or-later
package com.example.keyboard_assistant

import androidx.compose.ui.geometry.Offset

/**
 * Initializer for keyboard dimension data
 */
object KeyboardDimensionsInitializer {

    // List of predefined keyboard layout JSON definitions
    private val predefinedLayouts = listOf(
        """
            {
                "name" : "ninja-keyboard-v1",
                "dimensions": [
		    		[
		    			{"layout-pos" : 0, "corners" : [[0, 0], [1, 0], [1, 1], [0, 1]] },
		    			{"layout-pos" : 1, "corners" : [[1, 0], [2, 0], [2, 1], [1, 1]] },
		    			{"layout-pos" : 2, "corners" : [[2, 0], [3, 0], [3, 1], [2, 1]] },
		    			{"layout-pos" : 3, "corners" : [[3, 0], [4, 0], [4, 1], [3, 1]] },
		    			{"layout-pos" : 4, "corners" : [[4, 0], [5, 0], [5, 1], [4, 1]] },
		    			{"layout-pos" : 5, "corners" : [[5, 0], [6, 0], [6, 1], [5, 1]] },
		    			{"layout-pos" : 6, "corners" : [[6, 0], [7, 0], [7, 1], [6, 1]] },
		    			{"layout-pos" : 7, "corners" : [[7, 0], [8, 0], [8, 1], [7, 1]] },
		    			{"layout-pos" : 8, "corners" : [[8, 0], [9, 0], [9, 1], [8, 1]] },
		    			{"layout-pos" : 9, "corners" : [[9, 0], [10, 0], [10, 1], [9, 1]] },
		    			{"layout-pos" : 10, "corners" : [[10, 0], [11, 0], [11, 1], [10, 1]] },
		    			{"layout-pos" : 11, "corners" : [[11, 0], [12, 0], [12, 1], [11, 1]] },
		    			{"layout-pos" : 12, "corners" : [[12, 0], [13, 0], [13, 1], [12, 1]] },
		    			{"layout-pos" : 13, "corners" : [[13, 0], [14.75, 0], [14.75, 1], [13, 1]] },
		    			{"layout-pos" : 69, "corners" : [[14.75, 0], [15.75, 0], [15.75, 1], [14.75, 1]] }
		    		],
		    		[
		    			{"layout-pos" : 14, "corners" : [[0, 1], [1.5, 1], [1.5, 2], [0, 2]] },
		    			{"layout-pos" : 15, "corners" : [[1.5, 1], [2.5, 1], [2.5, 2], [1.5, 2]] },
		    			{"layout-pos" : 16, "corners" : [[2.5, 1], [3.5, 1], [3.5, 2], [2.5, 2]] },
		    			{"layout-pos" : 17, "corners" : [[3.5, 1], [4.5, 1], [4.5, 2], [3.5, 2]] },
		    			{"layout-pos" : 18, "corners" : [[4.5, 1], [5.5, 1], [5.5, 2], [4.5, 2]] },
		    			{"layout-pos" : 19, "corners" : [[5.5, 1], [6.5, 1], [6.5, 2], [5.5, 2]] },
		    			{"layout-pos" : 20, "corners" : [[6.5, 1], [7.5, 1], [7.5, 2], [6.5, 2]] },
		    			{"layout-pos" : 21, "corners" : [[7.5, 1], [8.5, 1], [8.5, 2], [7.5, 2]] },
		    			{"layout-pos" : 22, "corners" : [[8.5, 1], [9.5, 1], [9.5, 2], [8.5, 2]] },
		    			{"layout-pos" : 23, "corners" : [[9.5, 1], [10.5, 1], [10.5, 2], [9.5, 2]] },
		    			{"layout-pos" : 24, "corners" : [[10.5, 1], [11.5, 1], [11.5, 2], [10.5, 2]] },
		    			{"layout-pos" : 25, "corners" : [[11.5, 1], [12.5, 1], [12.5, 2], [11.5, 2]] },
		    			{"layout-pos" : 26, "corners" : [[12.5, 1], [13.5, 1], [13.5, 2], [12.5, 2]] },
		    			{"layout-pos" : 27, "corners" : [[13.5, 1], [14.75, 1], [14.75, 2], [13.5, 2]] },
		    			{"layout-pos" : 68, "corners" : [[14.75, 1], [15.75, 1], [15.75, 2], [14.75, 2]] }
		    		],
		    		[
		    			{"layout-pos" : 28, "corners" : [[0, 2], [1.75, 2], [1.75, 3], [0, 3]] },
		    			{"layout-pos" : 29, "corners" : [[1.75, 2], [2.75, 2], [2.75, 3], [1.75, 3]] },
		    			{"layout-pos" : 30, "corners" : [[2.75, 2], [3.75, 2], [3.75, 3], [2.75, 3]] },
		    			{"layout-pos" : 31, "corners" : [[3.75, 2], [4.75, 2], [4.75, 3], [3.75, 3]] },
		    			{"layout-pos" : 32, "corners" : [[4.75, 2], [5.75, 2], [5.75, 3], [4.75, 3]] },
		    			{"layout-pos" : 33, "corners" : [[5.75, 2], [6.75, 2], [6.75, 3], [5.75, 3]] },
		    			{"layout-pos" : 34, "corners" : [[6.75, 2], [7.75, 2], [7.75, 3], [6.75, 3]] },
		    			{"layout-pos" : 35, "corners" : [[7.75, 2], [8.75, 2], [8.75, 3], [7.75, 3]] },
		    			{"layout-pos" : 36, "corners" : [[8.75, 2], [9.75, 2], [9.75, 3], [8.75, 3]] },
		    			{"layout-pos" : 37, "corners" : [[9.75, 2], [10.75, 2], [10.75, 3], [9.75, 3]] },
		    			{"layout-pos" : 38, "corners" : [[10.75, 2], [11.75, 2], [11.75, 3], [10.75, 3]] },
		    			{"layout-pos" : 39, "corners" : [[11.75, 2], [12.75, 2], [12.75, 3], [11.75, 3]] },
		    			{"layout-pos" : 40, "corners" : [[12.75, 2], [14.75, 2], [14.75, 3], [12.75, 3]] },
		    			{"layout-pos" : 41, "corners" : [[14.75, 2], [15.75, 2], [15.75, 3], [14.75, 3]] }
		    		],
		    		[
		    			{"layout-pos" : 42, "corners" : [[0, 3], [2.25, 3], [2.25, 4], [0, 4]] },
		    			{"layout-pos" : 43, "corners" : [[2.25, 3], [3.25, 3], [3.25, 4], [2.25, 4]] },
		    			{"layout-pos" : 44, "corners" : [[3.25, 3], [4.25, 3], [4.25, 4], [3.25, 4]] },
		    			{"layout-pos" : 45, "corners" : [[4.25, 3], [5.25, 3], [5.25, 4], [4.25, 4]] },
		    			{"layout-pos" : 46, "corners" : [[5.25, 3], [6.25, 3], [6.25, 4], [5.25, 4]] },
		    			{"layout-pos" : 47, "corners" : [[6.25, 3], [7.25, 3], [7.25, 4], [6.25, 4]] },
		    			{"layout-pos" : 48, "corners" : [[7.25, 3], [8.25, 3], [8.25, 4], [7.25, 4]] },
		    			{"layout-pos" : 49, "corners" : [[8.25, 3], [9.25, 3], [9.25, 4], [8.25, 4]] },
		    			{"layout-pos" : 50, "corners" : [[9.25, 3], [10.25, 3], [10.25, 4], [9.25, 4]] },
		    			{"layout-pos" : 51, "corners" : [[10.25, 3], [11.25, 3], [11.25, 4], [10.25, 4]] },
		    			{"layout-pos" : 52, "corners" : [[11.25, 3], [12.25, 3], [12.25, 4], [11.25, 4]] },
		    			{"layout-pos" : 53, "corners" : [[12.25, 3], [13.75, 3], [13.75, 4], [12.25, 4]] },
		    			{"layout-pos" : 54, "corners" : [[13.75, 3], [14.75, 3], [14.75, 4], [13.75, 4]] },
		    			{"layout-pos" : 55, "corners" : [[14.75, 3], [15.75, 3], [15.75, 4], [14.75, 4]] }
		    		],
		    		[
		    			{"layout-pos" : 56, "corners" : [[0, 4], [1.25, 4], [1.25, 5], [0, 5]] },
		    			{"layout-pos" : 57, "corners" : [[1.25, 4], [2.5, 4], [2.5, 5], [1.25, 5]] },
		    			{"layout-pos" : 58, "corners" : [[2.5, 4], [3.75, 4], [3.75, 5], [2.5, 5]] },
		    			{"layout-pos" : 59, "corners" : [[3.75, 4], [4.75, 4], [4.75, 5], [3.75, 5]] },
		    			{"layout-pos" : 60, "corners" : [[4.75, 4], [7, 4], [7, 5], [4.75, 5]] },
		    			{"layout-pos" : 61, "corners" : [[7, 4], [9.25, 4], [9.25, 5], [7, 5]] },
		    			{"layout-pos" : 62, "corners" : [[9.25, 4], [10.25, 4], [10.25, 5], [9.25, 5]] },
		    			{"layout-pos" : 63, "corners" : [[10.25, 4], [11.5, 4], [11.5, 5], [10.25, 5]] },
		    			{"layout-pos" : 64, "corners" : [[11.5, 4], [12.75, 4], [12.75, 5], [11.5, 5]] },
		    			{"layout-pos" : 65, "corners" : [[12.75, 4], [13.75, 4], [13.75, 5], [12.75, 5]] },
		    			{"layout-pos" : 66, "corners" : [[13.75, 4], [14.75, 4], [14.75, 5], [13.75, 5]] },
		    			{"layout-pos" : 67, "corners" : [[14.75, 4], [15.75, 4], [15.75, 5], [14.75, 5]] }
		    		]
		    	]
            }""".trimIndent(),

        """
            {
                "name" : "ninja-keyboard-v1.4",
                "dimensions": [
		            [
			            {"layout-pos" : 0, "corners" : [[0, 0], [1, 0], [1, 1], [0, 1]] },
			            {"layout-pos" : 1, "corners" : [[1, 0], [2, 0], [2, 1], [1, 1]] },
			            {"layout-pos" : 2, "corners" : [[2, 0], [3, 0], [3, 1], [2, 1]] },
			            {"layout-pos" : 3, "corners" : [[3, 0], [4, 0], [4, 1], [3, 1]] },
			            {"layout-pos" : 4, "corners" : [[4, 0], [5, 0], [5, 1], [4, 1]] },
			            {"layout-pos" : 5, "corners" : [[5, 0], [6, 0], [6, 1], [5, 1]] },
			            {"layout-pos" : 6, "corners" : [[6, 0], [7, 0], [7, 1], [6, 1]] },
			            {"layout-pos" : 7, "corners" : [[7, 0], [8, 0], [8, 1], [7, 1]] },
			            {"layout-pos" : 8, "corners" : [[8, 0], [9, 0], [9, 1], [8, 1]] },
			            {"layout-pos" : 9, "corners" : [[9, 0], [10, 0], [10, 1], [9, 1]] },
			            {"layout-pos" : 10, "corners" : [[10, 0], [11, 0], [11, 1], [10, 1]] },
			            {"layout-pos" : 11, "corners" : [[11, 0], [12, 0], [12, 1], [11, 1]] },
			            {"layout-pos" : 12, "corners" : [[12, 0], [13, 0], [13, 1], [12, 1]] },
			            {"layout-pos" : 13, "corners" : [[13, 0], [15, 0], [15, 1], [13, 1]] }
		            ],
		            [
			            {"layout-pos" : 14, "corners" : [[0, 1], [1.5, 1], [1.5, 2], [0, 2]] },
			            {"layout-pos" : 15, "corners" : [[1.5, 1], [2.5, 1], [2.5, 2], [1.5, 2]] },
			            {"layout-pos" : 16, "corners" : [[2.5, 1], [3.5, 1], [3.5, 2], [2.5, 2]] },
			            {"layout-pos" : 17, "corners" : [[3.5, 1], [4.5, 1], [4.5, 2], [3.5, 2]] },
			            {"layout-pos" : 18, "corners" : [[4.5, 1], [5.5, 1], [5.5, 2], [4.5, 2]] },
			            {"layout-pos" : 19, "corners" : [[5.5, 1], [6.5, 1], [6.5, 2], [5.5, 2]] },
			            {"layout-pos" : 20, "corners" : [[6.5, 1], [7.5, 1], [7.5, 2], [6.5, 2]] },
			            {"layout-pos" : 21, "corners" : [[7.5, 1], [8.5, 1], [8.5, 2], [7.5, 2]] },
			            {"layout-pos" : 22, "corners" : [[8.5, 1], [9.5, 1], [9.5, 2], [8.5, 2]] },
			            {"layout-pos" : 23, "corners" : [[9.5, 1], [10.5, 1], [10.5, 2], [9.5, 2]] },
			            {"layout-pos" : 24, "corners" : [[10.5, 1], [11.5, 1], [11.5, 2], [10.5, 2]] },
			            {"layout-pos" : 25, "corners" : [[11.5, 1], [12.5, 1], [12.5, 2], [11.5, 2]] },
			            {"layout-pos" : 26, "corners" : [[12.5, 1], [13.5, 1], [13.5, 2], [12.5, 2]] },
			            {"layout-pos" : 27, "corners" : [[13.5, 1], [15, 1], [15, 2], [13.5, 2]] }
		            ],
		            [
			            {"layout-pos" : 28, "corners" : [[0, 2], [1.75, 2], [1.75, 3], [0, 3]] },
			            {"layout-pos" : 29, "corners" : [[1.75, 2], [2.75, 2], [2.75, 3], [1.75, 3]] },
			            {"layout-pos" : 30, "corners" : [[2.75, 2], [3.75, 2], [3.75, 3], [2.75, 3]] },
			            {"layout-pos" : 31, "corners" : [[3.75, 2], [4.75, 2], [4.75, 3], [3.75, 3]] },
			            {"layout-pos" : 32, "corners" : [[4.75, 2], [5.75, 2], [5.75, 3], [4.75, 3]] },
			            {"layout-pos" : 33, "corners" : [[5.75, 2], [6.75, 2], [6.75, 3], [5.75, 3]] },
			            {"layout-pos" : 34, "corners" : [[6.75, 2], [7.75, 2], [7.75, 3], [6.75, 3]] },
			            {"layout-pos" : 35, "corners" : [[7.75, 2], [8.75, 2], [8.75, 3], [7.75, 3]] },
			            {"layout-pos" : 36, "corners" : [[8.75, 2], [9.75, 2], [9.75, 3], [8.75, 3]] },
			            {"layout-pos" : 37, "corners" : [[9.75, 2], [10.75, 2], [10.75, 3], [9.75, 3]] },
			            {"layout-pos" : 38, "corners" : [[10.75, 2], [11.75, 2], [11.75, 3], [10.75, 3]] },
			            {"layout-pos" : 39, "corners" : [[11.75, 2], [12.75, 2], [12.75, 3], [11.75, 3]] },
			            {"layout-pos" : 40, "corners" : [[12.75, 2], [15, 2], [15, 3], [12.75, 3]] }
		            ],
		            [
			            {"layout-pos" : 42, "corners" : [[0, 3], [2.25, 3], [2.25, 4], [0, 4]] },
			            {"layout-pos" : 43, "corners" : [[2.25, 3], [3.25, 3], [3.25, 4], [2.25, 4]] },
			            {"layout-pos" : 44, "corners" : [[3.25, 3], [4.25, 3], [4.25, 4], [3.25, 4]] },
			            {"layout-pos" : 45, "corners" : [[4.25, 3], [5.25, 3], [5.25, 4], [4.25, 4]] },
			            {"layout-pos" : 46, "corners" : [[5.25, 3], [6.25, 3], [6.25, 4], [5.25, 4]] },
			            {"layout-pos" : 47, "corners" : [[6.25, 3], [7.25, 3], [7.25, 4], [6.25, 4]] },
			            {"layout-pos" : 48, "corners" : [[7.25, 3], [8.25, 3], [8.25, 4], [7.25, 4]] },
			            {"layout-pos" : 49, "corners" : [[8.25, 3], [9.25, 3], [9.25, 4], [8.25, 4]] },
			            {"layout-pos" : 50, "corners" : [[9.25, 3], [10.25, 3], [10.25, 4], [9.25, 4]] },
			            {"layout-pos" : 51, "corners" : [[10.25, 3], [11.25, 3], [11.25, 4], [10.25, 4]] },
			            {"layout-pos" : 52, "corners" : [[11.25, 3], [12.25, 3], [12.25, 4], [11.25, 4]] },
			            {"layout-pos" : 53, "corners" : [[12.25, 3], [15, 3], [15, 4], [12.25, 4]] }
		            ],
		            [
			            {"layout-pos" : 56, "corners" : [[0, 4], [1.25, 4], [1.25, 5], [0, 5]] },
			            {"layout-pos" : 57, "corners" : [[1.25, 4], [2.5, 4], [2.5, 5], [1.25, 5]] },
			            {"layout-pos" : 58, "corners" : [[2.5, 4], [3.75, 4], [3.75, 5], [2.5, 5]] },
			            {"layout-pos" : 59, "corners" : [[3.75, 4], [10, 4], [10, 5], [3.75, 5]] },
			            {"layout-pos" : 64, "corners" : [[10, 4], [11.25, 4], [11.25, 5], [10, 5]] },
			            {"layout-pos" : 65, "corners" : [[11.25, 4], [12.5, 4], [12.5, 5], [11.25, 5]] },
			            {"layout-pos" : 66, "corners" : [[12.5, 4], [13.75, 4], [13.75, 5], [12.5, 5]] },
			            {"layout-pos" : 67, "corners" : [[13.75, 4], [15, 4], [15, 5], [13.75, 5]] }
		            ]
	            ]
            }""".trimIndent()
    )

    /**
     * Initialize the keyboard dimensions repository with predefined layouts
     */
    fun initialize() {
        android.util.Log.d("KeyboardDimensions", "Initializing keyboard dimensions...")

        var successCount = 0
        var totalKeys = 0

        // Initialize all predefined layouts
        predefinedLayouts.forEach { jsonString ->
            try {
                val layout = KeyboardDimensionsRepository.parseLayoutFromJson(jsonString)
                if (layout != null) {
                    KeyboardDimensionsRepository.addLayout(layout)
                    val keyCount = layout.dimensions.sumOf { it.size }
                    totalKeys += keyCount
                    successCount++
                    android.util.Log.d("KeyboardDimensions", "Successfully initialized ${layout.name} layout with $keyCount keys")
                } else {
                    android.util.Log.e("KeyboardDimensions", "Failed to parse layout: layout is null")
                }
            } catch (e: Exception) {
                android.util.Log.e("KeyboardDimensions", "Error initializing keyboard layout: ${e.message}", e)
            }
        }

        android.util.Log.d("KeyboardDimensions", "Initialization complete: $successCount/$${predefinedLayouts.size} layouts loaded with total $totalKeys keys")
    }

    /**
     * Add a new keyboard layout from JSON string
     *
     * @param json The JSON string containing the keyboard layout data
     * @return The name of the added layout, or null if parsing failed
     */
    fun addLayoutFromJson(json: String): String? {
        val layout = KeyboardDimensionsRepository.parseLayoutFromJson(json)
        if (layout != null) {
            KeyboardDimensionsRepository.addLayout(layout)
            return layout.name
        }
        return null
    }
}
