package com.example.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.model.FloatingButtonConfig
import com.example.model.FloatingButtonTriggerMode
import com.example.model.GameProfile
import com.example.model.MacroData
import com.example.model.MacroJsonSerializer
import com.example.model.RepeatMode

@Entity(tableName = "macros")
data class MacroEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val description: String,
    val strokesJson: String,
    val recordedWidth: Int,
    val recordedHeight: Int,
    val recordedOrientation: Int,
    val defaultSpeed: Float,
    val repeatMode: String,
    val repeatCount: Int,
    val createdAt: Long,
    val updatedAt: Long,
    val lastPlayedAt: Long?
) {
    fun toDomain(): MacroData = MacroData(
        id = id,
        name = name,
        description = description,
        strokes = MacroJsonSerializer.strokesFromJson(strokesJson),
        recordedWidth = recordedWidth,
        recordedHeight = recordedHeight,
        recordedOrientation = recordedOrientation,
        defaultSpeed = defaultSpeed,
        repeatMode = runCatching { RepeatMode.valueOf(repeatMode) }.getOrDefault(RepeatMode.ONCE),
        repeatCount = repeatCount,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastPlayedAt = lastPlayedAt
    )

    companion object {
        fun fromDomain(macro: MacroData): MacroEntity = MacroEntity(
            id = macro.id,
            name = macro.name,
            description = macro.description,
            strokesJson = MacroJsonSerializer.strokesToJson(macro.strokes),
            recordedWidth = macro.recordedWidth,
            recordedHeight = macro.recordedHeight,
            recordedOrientation = macro.recordedOrientation,
            defaultSpeed = macro.defaultSpeed,
            repeatMode = macro.repeatMode.name,
            repeatCount = macro.repeatCount,
            createdAt = macro.createdAt,
            updatedAt = macro.updatedAt,
            lastPlayedAt = macro.lastPlayedAt
        )
    }
}

@Entity(
    tableName = "floating_buttons",
    indices = [Index(value = ["macroId"])]
)
data class FloatingButtonEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val macroId: Long?,
    val label: String,
    val colorArgb: Long,
    val sizeDp: Int,
    val alpha: Float,
    val posX: Int,
    val posY: Int,
    val isEnabled: Boolean,
    val triggerMode: String = FloatingButtonTriggerMode.FOLLOW_MACRO.name
) {
    fun toDomain(): FloatingButtonConfig = FloatingButtonConfig(
        id = id,
        macroId = macroId,
        label = label,
        colorArgb = colorArgb,
        sizeDp = sizeDp,
        alpha = alpha,
        posX = posX,
        posY = posY,
        isEnabled = isEnabled,
        triggerMode = runCatching { FloatingButtonTriggerMode.valueOf(triggerMode) }
            .getOrDefault(FloatingButtonTriggerMode.FOLLOW_MACRO)
    )

    companion object {
        fun fromDomain(config: FloatingButtonConfig): FloatingButtonEntity = FloatingButtonEntity(
            id = config.id,
            macroId = config.macroId,
            label = config.label,
            colorArgb = config.colorArgb,
            sizeDp = config.sizeDp,
            alpha = config.alpha,
            posX = config.posX,
            posY = config.posY,
            isEnabled = config.isEnabled,
            triggerMode = config.triggerMode.name
        )
    }
}

@Entity(
    tableName = "game_profiles",
    indices = [Index(value = ["isActive"])]
)
data class GameProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val assignedMacroIdsJson: String,
    val buttonSnapshotsJson: String,
    val defaultSpeed: Float,
    val repeatMode: String,
    val repeatCount: Int,
    val turboZeroGapEnabled: Boolean,
    val isActive: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val lastActivatedAt: Long?
) {
    fun toDomain(): GameProfile = GameProfile(
        id = id,
        name = name,
        assignedMacroIds = MacroJsonSerializer.macroIdsFromJson(assignedMacroIdsJson),
        buttonSnapshots = MacroJsonSerializer.profileButtonsFromJson(buttonSnapshotsJson),
        defaultSpeed = defaultSpeed,
        repeatMode = runCatching { RepeatMode.valueOf(repeatMode) }.getOrDefault(RepeatMode.ONCE),
        repeatCount = repeatCount,
        turboZeroGapEnabled = turboZeroGapEnabled,
        isActive = isActive,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastActivatedAt = lastActivatedAt
    )

    companion object {
        fun fromDomain(profile: GameProfile): GameProfileEntity = GameProfileEntity(
            id = profile.id,
            name = profile.name,
            assignedMacroIdsJson = MacroJsonSerializer.macroIdsToJson(profile.assignedMacroIds),
            buttonSnapshotsJson = MacroJsonSerializer.profileButtonsToJson(profile.buttonSnapshots),
            defaultSpeed = profile.defaultSpeed,
            repeatMode = profile.repeatMode.name,
            repeatCount = profile.repeatCount,
            turboZeroGapEnabled = profile.turboZeroGapEnabled,
            isActive = profile.isActive,
            createdAt = profile.createdAt,
            updatedAt = profile.updatedAt,
            lastActivatedAt = profile.lastActivatedAt
        )
    }
}
