package com.example.overlay

import com.example.model.AppSettings
import com.example.model.DockEdge
import com.example.model.FloatingButtonConfig
import com.example.model.MacroData

/**
 * Pure screen-space rectangle used by [AutoButtonPlacementPlanner] so placement math is 100%
 * deterministic and unit-testable in pure JVM without Android Rect dependencies.
 */
data class ScreenBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun overlaps(other: ScreenBox, paddingPx: Int = 0): Boolean {
        return left - paddingPx < other.right &&
            right + paddingPx > other.left &&
            top - paddingPx < other.bottom &&
            bottom + paddingPx > other.top
    }
}

/**
 * Plans safe, non-overlapping screen coordinates and duplicate-safe creation for automatic
 * floating trigger buttons spawned when a user quick-saves a recording.
 */
object AutoButtonPlacementPlanner {

    fun hasButtonForMacro(existingButtons: List<FloatingButtonConfig>, macroId: Long): Boolean {
        if (macroId <= 0L) return false
        return existingButtons.any { it.macroId == macroId }
    }

    fun deriveShortLabel(macroName: String, fallbackIndex: Int): String {
        val trimmed = macroName.trim()
        val macroNumMatch = Regex("^macro\\s+(\\d+)$", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (macroNumMatch != null) {
            return "M${macroNumMatch.groupValues[1]}".take(6)
        }
        return trimmed.ifBlank { "M$fallbackIndex" }.take(6)
    }

    /**
     * Builds a new enabled [FloatingButtonConfig] bound to [macro] if no button already points to
     * [macro.id]. Returns null if [macro.id] is invalid or a duplicate button already exists.
     */
    fun buildAutoButtonForMacro(
        macro: MacroData,
        existingButtons: List<FloatingButtonConfig>,
        settings: AppSettings,
        screenWidthPx: Int,
        screenHeightPx: Int,
        buttonSizePx: Int,
        dockBox: ScreenBox? = null,
        safeMarginPx: Int = 24,
        topSafeInsetPx: Int = 110,
        bottomSafeInsetPx: Int = 140,
        buttonGapPx: Int = 20
    ): FloatingButtonConfig? {
        if (macro.id <= 0L) return null
        if (hasButtonForMacro(existingButtons, macro.id)) return null

        val (chosenX, chosenY) = planCoordinatesAvoidingBoxes(
            existingButtons = existingButtons,
            settings = settings,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            buttonSizePx = buttonSizePx,
            dockBox = dockBox,
            safeMarginPx = safeMarginPx,
            topSafeInsetPx = topSafeInsetPx,
            bottomSafeInsetPx = bottomSafeInsetPx,
            buttonGapPx = buttonGapPx
        )

        return FloatingButtonConfig(
            id = 0L,
            macroId = macro.id,
            label = deriveShortLabel(macro.name, existingButtons.size + 1),
            colorArgb = settings.defaultButtonColorArgb,
            sizeDp = settings.defaultButtonSizeDp.coerceIn(48, 88),
            alpha = settings.defaultButtonAlpha.coerceIn(0.30f, 1.0f),
            posX = chosenX,
            posY = chosenY,
            isEnabled = true,
            triggerMode = com.example.model.FloatingButtonTriggerMode.FOLLOW_MACRO
        )
    }

    fun planCoordinatesAvoidingBoxes(
        existingButtons: List<FloatingButtonConfig>,
        settings: AppSettings,
        screenWidthPx: Int,
        screenHeightPx: Int,
        buttonSizePx: Int,
        dockBox: ScreenBox? = null,
        safeMarginPx: Int = 24,
        topSafeInsetPx: Int = 110,
        bottomSafeInsetPx: Int = 140,
        buttonGapPx: Int = 20,
        fallbackIndex: Int = existingButtons.size
    ): Pair<Int, Int> {
        val safeW = screenWidthPx.coerceAtLeast(buttonSizePx + safeMarginPx * 2)
        val safeH = screenHeightPx.coerceAtLeast(buttonSizePx + topSafeInsetPx + bottomSafeInsetPx)
        val minX = safeMarginPx.coerceAtLeast(0)
        val maxX = (safeW - buttonSizePx - safeMarginPx).coerceAtLeast(minX)
        val minY = topSafeInsetPx.coerceAtLeast(safeMarginPx)
        val maxY = (safeH - buttonSizePx - bottomSafeInsetPx).coerceAtLeast(minY)

        val occupiedBoxes = buildList {
            if (dockBox != null) add(dockBox)
            existingButtons.forEach { btn ->
                val approxSize = buttonSizePx.coerceAtLeast(48)
                add(ScreenBox(btn.posX, btn.posY, btn.posX + approxSize, btn.posY + approxSize))
            }
        }

        val step = (buttonSizePx + buttonGapPx).coerceAtLeast(64)
        val columnXs = buildList {
            if (settings.dockEdge == DockEdge.LEFT) {
                var x = maxX
                while (x >= minX) {
                    add(x)
                    x -= step
                }
            } else {
                var x = minX
                while (x <= maxX) {
                    add(x)
                    x += step
                }
            }
            if (isEmpty()) add(minX)
        }

        val rowYs = buildList {
            var y = minY
            while (y <= maxY) {
                add(y)
                y += step
            }
            if (isEmpty()) add(minY)
        }

        var chosenX = columnXs.first()
        var chosenY = rowYs.first()
        var foundClearSpot = false

        outer@ for (x in columnXs) {
            for (y in rowYs) {
                val candidate = ScreenBox(x, y, x + buttonSizePx, y + buttonSizePx)
                val collides = occupiedBoxes.any { it.overlaps(candidate, paddingPx = buttonGapPx / 2) }
                if (!collides) {
                    chosenX = x
                    chosenY = y
                    foundClearSpot = true
                    break@outer
                }
            }
        }

        if (!foundClearSpot) {
            val col = fallbackIndex % columnXs.size
            val row = (fallbackIndex / columnXs.size) % rowYs.size
            chosenX = columnXs[col].coerceIn(minX, maxX)
            chosenY = rowYs[row].coerceIn(minY, maxY)
        }

        return chosenX.coerceIn(minX, maxX) to chosenY.coerceIn(minY, maxY)
    }
}
