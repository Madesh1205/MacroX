package com.example.accessibility

/**
 * Pure, unit-testable key-event state machine for MacroX hardware key shortcuts:
 * - Volume Down: Emergency STOP ALL (preserved when playback or motion capture is active).
 * - Volume Up: Hold-to-Repeat active dock macro while held, stopping immediately on release.
 *
 * Tracks key-down / key-up state so OS auto-repeated ACTION_DOWN events never start independent
 * holds or restart playback. Only intercepts Volume Up while the MacroX overlay dock is active
 * and not recording so normal phone volume works everywhere else.
 */
class VolumeKeyController {

    @Volatile
    var isVolumeUpHeld: Boolean = false
        private set

    fun onKeyEvent(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        volumeDownStopEnabled: Boolean,
        volumeUpHoldEnabled: Boolean,
        isOverlayActive: Boolean,
        isRecordingActive: Boolean,
        isPlaybackOrCaptureActive: Boolean,
        onEmergencyStop: () -> Unit,
        onVolumeUpHoldStart: () -> Unit,
        onVolumeUpHoldStop: () -> Unit
    ): Boolean {
        if (keyCode == KEYCODE_VOLUME_DOWN && action == ACTION_DOWN) {
            if (volumeDownStopEnabled && (isPlaybackOrCaptureActive || isVolumeUpHeld)) {
                isVolumeUpHeld = false
                onEmergencyStop()
                return true
            }
            return false
        }

        if (keyCode == KEYCODE_VOLUME_UP) {
            if (action == ACTION_DOWN) {
                if (volumeUpHoldEnabled && isOverlayActive && !isRecordingActive) {
                    if (!isVolumeUpHeld && repeatCount == 0) {
                        isVolumeUpHeld = true
                        onVolumeUpHoldStart()
                    }
                    // Consume both initial press and repeated ACTION_DOWN events while held
                    return true
                }
                return false
            }

            if (action == ACTION_UP) {
                if (isVolumeUpHeld) {
                    isVolumeUpHeld = false
                    onVolumeUpHoldStop()
                    return true
                }
                return false
            }
        }

        return false
    }

    /**
     * Safely clears any held state on service interruption, disconnection, or overlay close.
     */
    fun reset(onVolumeUpHoldStop: () -> Unit = {}) {
        if (isVolumeUpHeld) {
            isVolumeUpHeld = false
            onVolumeUpHoldStop()
        }
    }

    companion object {
        // Standard Android KeyEvent constants kept as primitives for pure-JVM testability
        const val KEYCODE_VOLUME_UP = 24
        const val KEYCODE_VOLUME_DOWN = 25
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
    }
}
