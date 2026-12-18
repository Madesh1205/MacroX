package com.example.overlay

import com.example.model.MacroData
import com.example.playback.PlaybackEngine

enum class FloatingButtonTapOutcome {
    STARTED,
    STOPPED,
    UNASSIGNED
}

/**
 * Coordinates independent per-button tap-to-start / tap-to-stop / tap-to-restart behavior
 * for MacroX floating macro buttons.
 *
 * Key guarantees:
 * 1. Captures whether the button's macro was already playing on ACTION_DOWN ([onButtonPressDown])
 *    so that if Android's Accessibility framework cancels the in-flight gesture during the brief
 *    press-to-release tap window, ACTION_UP still completes as a clean STOP instead of accidentally
 *    restarting playback.
 * 2. Stops ONLY this button's macro via [PlaybackEngine.stopMacro] so other configured floating
 *    macro buttons continue maintaining independent playback states.
 * 3. Delegates start/stop atomically to [PlaybackEngine] so duplicate instances of the same macro
 *    cannot launch even under rapid repeated taps.
 */
class FloatingMacroButtonToggleController(
    private val playbackEngine: PlaybackEngine
) {
    private val wasPlayingOnDownByButton = LinkedHashMap<Long, Boolean>()

    fun onButtonPressDown(buttonId: Long, macroId: Long?) {
        wasPlayingOnDownByButton[buttonId] = macroId != null && playbackEngine.isPlayingMacro(macroId)
    }

    fun onButtonPressCancelledOrDragged(buttonId: Long) {
        wasPlayingOnDownByButton.remove(buttonId)
    }

    fun onButtonTapped(
        buttonId: Long,
        macro: MacroData?,
        targetWidth: Int,
        targetHeight: Int,
        turboZeroGap: Boolean,
        repeatModeOverride: com.example.model.RepeatMode? = null
    ): FloatingButtonTapOutcome {
        val wasPlayingOnDown = wasPlayingOnDownByButton.remove(buttonId) ?: false
        if (macro == null) {
            return FloatingButtonTapOutcome.UNASSIGNED
        }
        if (wasPlayingOnDown) {
            playbackEngine.stopMacro(macro.id)
            playbackEngine.clearMessageState()
            return FloatingButtonTapOutcome.STOPPED
        }
        val started = playbackEngine.toggleMacro(
            macro = macro,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            buttonId = buttonId,
            repeatModeOverride = repeatModeOverride,
            turboZeroGap = turboZeroGap
        )
        return if (started) FloatingButtonTapOutcome.STARTED else FloatingButtonTapOutcome.STOPPED
    }

    fun clearAll() {
        wasPlayingOnDownByButton.clear()
    }
}
