package com.example.overlay

import com.example.model.AppSettings
import com.example.model.DockEdge
import com.example.model.FloatingButtonConfig

data class OverlayOverlapReport(
    val dockOverlappingButtonIds: Set<Long> = emptySet(),
    val buttonOverlappingIds: Set<Long> = emptySet(),
    val dockBox: ScreenBox
) {
    val hasDockOverlap: Boolean
        get() = dockOverlappingButtonIds.isNotEmpty()

    val hasAnyOverlap: Boolean
        get() = dockOverlappingButtonIds.isNotEmpty() || buttonOverlappingIds.isNotEmpty()
}

/**
 * Pure Kotlin geometry helper shared across FloatingOverlayService, AutoButtonPlacementPlanner,
 * MacroRepository, GameMacroViewModel, and FloatingButtonPreview so on-screen placement and live
 * preview overlap warnings match 1:1 and remain unit-testable in pure JVM.
 */
object OverlayLayoutSafety {

    const val DEFAULT_SCREEN_WIDTH_PX = 1080
    const val DEFAULT_SCREEN_HEIGHT_PX = 2400
    const val UNINITIALIZED_DOCK_POS_Y = -1
    private const val DEFAULT_DOCK_VERTICAL_RATIO = 0.44f

    fun resolveSafeDockCoordinates(
        settings: AppSettings,
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float,
        dockWidthPx: Int,
        dockHeightPx: Int,
        statusBarHeightPx: Int = 0
    ): Pair<Int, Int> {
        val safeW = screenWidthPx.coerceAtLeast(360)
        val safeH = screenHeightPx.coerceAtLeast(640)
        val marginPx = (12f * density).toInt().coerceAtLeast(8)
        val minY = maxOf(statusBarHeightPx + marginPx, (56f * density).toInt())
        val maxX = (safeW - dockWidthPx - marginPx).coerceAtLeast(marginPx)
        val maxY = (safeH - dockHeightPx - marginPx).coerceAtLeast(minY)

        val resolvedX = when {
            settings.dockPosX < 0 || (settings.dockPosY == UNINITIALIZED_DOCK_POS_Y) -> {
                if (settings.dockEdge == DockEdge.RIGHT) maxX else marginPx
            }
            else -> settings.dockPosX.coerceIn(0, maxX)
        }

        val resolvedY = if (settings.dockPosY < 0) {
            (safeH * DEFAULT_DOCK_VERTICAL_RATIO).toInt().coerceIn(minY, maxY)
        } else {
            settings.dockPosY.coerceIn(minY, maxY)
        }
        return resolvedX to resolvedY
    }

    fun estimateDockBox(
        settings: AppSettings,
        screenWidthPx: Int = DEFAULT_SCREEN_WIDTH_PX,
        screenHeightPx: Int = DEFAULT_SCREEN_HEIGHT_PX,
        density: Float = 2.75f,
        collapsed: Boolean = settings.floatingPanelCollapsedByDefault
    ): ScreenBox {
        val dockWidthPx = ((if (collapsed) 48f else 220f) * density).toInt()
        val dockHeightPx = ((if (collapsed) 52f else 74f) * density).toInt()
        val (x, y) = resolveSafeDockCoordinates(
            settings = settings,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            density = density,
            dockWidthPx = dockWidthPx,
            dockHeightPx = dockHeightPx
        )
        return ScreenBox(x, y, x + dockWidthPx, y + dockHeightPx)
    }

    fun estimateButtonBox(button: FloatingButtonConfig, density: Float = 2.75f): ScreenBox {
        val sizePx = (button.sizeDp.coerceIn(48, 88) * density).toInt().coerceAtLeast(48)
        return ScreenBox(
            left = button.posX.coerceAtLeast(0),
            top = button.posY.coerceAtLeast(0),
            right = button.posX.coerceAtLeast(0) + sizePx,
            bottom = button.posY.coerceAtLeast(0) + sizePx
        )
    }

    fun detectLayoutOverlaps(
        buttons: List<FloatingButtonConfig>,
        settings: AppSettings,
        screenWidthPx: Int = DEFAULT_SCREEN_WIDTH_PX,
        screenHeightPx: Int = DEFAULT_SCREEN_HEIGHT_PX,
        density: Float = 2.75f
    ): OverlayOverlapReport {
        val dockBox = estimateDockBox(
            settings = settings,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            density = density
        )
        val enabledButtons = buttons.filter { it.isEnabled }
        val dockOverlaps = LinkedHashSet<Long>()
        val buttonOverlaps = LinkedHashSet<Long>()
        val boxes = enabledButtons.map { it to estimateButtonBox(it, density) }

        val paddingPx = (6f * density).toInt().coerceAtLeast(6)
        for ((btn, box) in boxes) {
            if (box.overlaps(dockBox, paddingPx = paddingPx)) {
                dockOverlaps.add(btn.id)
            }
        }
        for (i in boxes.indices) {
            for (j in i + 1 until boxes.size) {
                val (btnA, boxA) = boxes[i]
                val (btnB, boxB) = boxes[j]
                if (boxA.overlaps(boxB, paddingPx = 0)) {
                    buttonOverlaps.add(btnA.id)
                    buttonOverlaps.add(btnB.id)
                }
            }
        }

        return OverlayOverlapReport(
            dockOverlappingButtonIds = dockOverlaps,
            buttonOverlappingIds = buttonOverlaps,
            dockBox = dockBox
        )
    }

    fun planSafePositionsForButtons(
        buttons: List<FloatingButtonConfig>,
        settings: AppSettings,
        screenWidthPx: Int = DEFAULT_SCREEN_WIDTH_PX,
        screenHeightPx: Int = DEFAULT_SCREEN_HEIGHT_PX,
        density: Float = 2.75f
    ): List<FloatingButtonConfig> {
        if (buttons.isEmpty()) return emptyList()
        val dockBox = estimateDockBox(
            settings = settings,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            density = density
        )
        val placed = ArrayList<FloatingButtonConfig>(buttons.size)
        val safeMarginPx = (18f * density).toInt().coerceAtLeast(16)
        val topInsetPx = (96f * density).toInt().coerceAtLeast(96)
        val bottomInsetPx = (96f * density).toInt().coerceAtLeast(96)
        val gapPx = (16f * density).toInt().coerceAtLeast(14)

        for ((index, button) in buttons.withIndex()) {
            val btnSizePx = (button.sizeDp.coerceIn(48, 88) * density).toInt().coerceAtLeast(48)
            val planned = AutoButtonPlacementPlanner.planCoordinatesAvoidingBoxes(
                existingButtons = placed,
                settings = settings,
                screenWidthPx = screenWidthPx,
                screenHeightPx = screenHeightPx,
                buttonSizePx = btnSizePx,
                dockBox = dockBox,
                safeMarginPx = safeMarginPx,
                topSafeInsetPx = topInsetPx,
                bottomSafeInsetPx = bottomInsetPx,
                buttonGapPx = gapPx,
                fallbackIndex = index
            )
            placed.add(button.copy(posX = planned.first, posY = planned.second))
        }
        return placed
    }
}
