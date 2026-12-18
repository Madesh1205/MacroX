package com.example.overlay

import com.example.playback.PlaybackEngine

/**
 * Identifies which hold trigger currently owns the Direct Mode hardware finger-release monitor.
 */
sealed class HardwareHoldOwner {
    data class FloatingButton(val buttonId: Long, val macroId: Long) : HardwareHoldOwner()
    data class DockPlay(val macroId: Long) : HardwareHoldOwner()
}

/**
 * Coordinates hold-to-repeat playback ownership across floating macro buttons, the dock Play
 * trigger, Volume-Up hardware holds, and Direct Mode hardware finger-release monitoring.
 *
 * Key invariant:
 * Releasing ANY held trigger (via touch UP/CANCEL or via Direct Mode hardware finger-lift)
 * stops ONLY the macro owned by that held trigger via [PlaybackEngine.stopMacro] and cancels
 * ONLY that trigger's hold state. It NEVER calls [PlaybackEngine.stopAll], preserving
 * independent toggle-button loops and other concurrently active macro sessions.
 */
class HoldPlaybackSessionCoordinator(
    private val playbackEngine: PlaybackEngine
) {
    private val activeButtonHoldMacroIds = LinkedHashMap<Long, Long>()
    private var activeDockHoldMacroId: Long? = null
    private var activeVolumeUpHoldMacroId: Long? = null
    private var activeHardwareMonitorSeq: Long? = null
    private var activeHardwareMonitorOwner: HardwareHoldOwner? = null

    val hasActiveButtonHolds: Boolean
        get() = activeButtonHoldMacroIds.isNotEmpty()

    val hasActiveDockHold: Boolean
        get() = activeDockHoldMacroId != null

    val currentHardwareOwner: HardwareHoldOwner?
        get() = activeHardwareMonitorOwner

    fun registerHardwareMonitorOwner(sessionSeq: Long, owner: HardwareHoldOwner) {
        activeHardwareMonitorSeq = sessionSeq
        activeHardwareMonitorOwner = owner
    }

    fun clearHardwareMonitorOwner(sessionSeq: Long? = null) {
        if (sessionSeq == null || activeHardwareMonitorSeq == sessionSeq) {
            activeHardwareMonitorSeq = null
            activeHardwareMonitorOwner = null
        }
    }

    fun onFloatingButtonHoldStarted(buttonId: Long, macroId: Long) {
        activeButtonHoldMacroIds[buttonId] = macroId
    }

    fun onFloatingButtonHoldStopped(buttonId: Long, fallbackMacroId: Long? = null): Long? {
        val ownedMacroId = activeButtonHoldMacroIds.remove(buttonId) ?: fallbackMacroId
        val hwOwner = activeHardwareMonitorOwner
        if (hwOwner is HardwareHoldOwner.FloatingButton && hwOwner.buttonId == buttonId) {
            activeHardwareMonitorOwner = null
            activeHardwareMonitorSeq = null
        }
        if (ownedMacroId != null) {
            playbackEngine.stopMacro(ownedMacroId)
        }
        return ownedMacroId
    }

    fun onFloatingButtonHoldStoppedByEngine(buttonId: Long) {
        activeButtonHoldMacroIds.remove(buttonId)
        val hwOwner = activeHardwareMonitorOwner
        if (hwOwner is HardwareHoldOwner.FloatingButton && hwOwner.buttonId == buttonId) {
            activeHardwareMonitorOwner = null
            activeHardwareMonitorSeq = null
        }
    }

    fun onDockHoldStarted(macroId: Long) {
        activeDockHoldMacroId = macroId
    }

    fun onDockHoldStopped(): Long? {
        val ownedMacroId = activeDockHoldMacroId
        activeDockHoldMacroId = null
        if (activeHardwareMonitorOwner is HardwareHoldOwner.DockPlay) {
            activeHardwareMonitorOwner = null
            activeHardwareMonitorSeq = null
        }
        if (ownedMacroId != null) {
            playbackEngine.stopMacro(ownedMacroId)
        }
        return ownedMacroId
    }

    fun onDockHoldStoppedByEngine() {
        activeDockHoldMacroId = null
        if (activeHardwareMonitorOwner is HardwareHoldOwner.DockPlay) {
            activeHardwareMonitorOwner = null
            activeHardwareMonitorSeq = null
        }
    }

    fun onVolumeUpHoldStarted(macroId: Long) {
        activeVolumeUpHoldMacroId = macroId
    }

    fun onVolumeUpHoldStopped(): Long? {
        val ownedMacroId = activeVolumeUpHoldMacroId
        activeVolumeUpHoldMacroId = null
        if (ownedMacroId != null) {
            playbackEngine.stopMacro(ownedMacroId)
        }
        return ownedMacroId
    }

    fun onVolumeUpHoldStoppedByEngine() {
        activeVolumeUpHoldMacroId = null
    }

    fun findOrphanedHeldButtons(activeMacroIds: Set<Long>): List<Long> {
        return activeButtonHoldMacroIds.entries
            .filter { (_, macroId) -> macroId !in activeMacroIds }
            .map { it.key }
    }

    fun isDockHoldOrphaned(activeMacroIds: Set<Long>): Boolean {
        val macroId = activeDockHoldMacroId ?: return false
        return macroId !in activeMacroIds
    }

    fun isVolumeUpHoldOrphaned(activeMacroIds: Set<Long>): Boolean {
        val macroId = activeVolumeUpHoldMacroId ?: return false
        return macroId !in activeMacroIds
    }

    /**
     * Handles physical finger lift or monitor disconnect detected by Direct Mode hardware
     * monitoring. Stops ONLY the playback session owned by that hardware hold (never calling
     * [PlaybackEngine.stopAll] and never stopping unrelated toggle-button playbacks).
     *
     * @return the [HardwareHoldOwner] that was released, or `null` if [sessionSeq] was stale.
     */
    fun onHardwareHoldReleased(
        sessionSeq: Long? = null,
        onCancelButtonController: (Long) -> Unit = {},
        onCancelDockController: () -> Unit = {}
    ): HardwareHoldOwner? {
        if (sessionSeq != null && activeHardwareMonitorSeq != null && sessionSeq != activeHardwareMonitorSeq) {
            return null
        }
        val owner = activeHardwareMonitorOwner
        activeHardwareMonitorOwner = null
        activeHardwareMonitorSeq = null

        when (owner) {
            is HardwareHoldOwner.FloatingButton -> {
                val macroId = activeButtonHoldMacroIds.remove(owner.buttonId) ?: owner.macroId
                onCancelButtonController(owner.buttonId)
                playbackEngine.stopMacro(macroId)
                return owner
            }
            is HardwareHoldOwner.DockPlay -> {
                val macroId = activeDockHoldMacroId ?: owner.macroId
                activeDockHoldMacroId = null
                onCancelDockController()
                playbackEngine.stopMacro(macroId)
                return owner
            }
            null -> {
                // Defensive fallback: stop ONLY actively held screen triggers, NEVER toggle sessions.
                val heldButtons = activeButtonHoldMacroIds.entries.toList()
                activeButtonHoldMacroIds.clear()
                for ((buttonId, macroId) in heldButtons) {
                    onCancelButtonController(buttonId)
                    playbackEngine.stopMacro(macroId)
                }
                val dockMacro = activeDockHoldMacroId
                if (dockMacro != null) {
                    activeDockHoldMacroId = null
                    onCancelDockController()
                    playbackEngine.stopMacro(dockMacro)
                }
                return null
            }
        }
    }

    fun clearAllHoldTracking() {
        activeButtonHoldMacroIds.clear()
        activeDockHoldMacroId = null
        activeVolumeUpHoldMacroId = null
        activeHardwareMonitorOwner = null
        activeHardwareMonitorSeq = null
    }
}
