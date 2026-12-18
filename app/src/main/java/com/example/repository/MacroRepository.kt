package com.example.repository

import androidx.room.withTransaction
import com.example.database.AppDatabase
import com.example.database.FloatingButtonDao
import com.example.database.FloatingButtonEntity
import com.example.database.GameProfileDao
import com.example.database.GameProfileEntity
import com.example.database.MacroDao
import com.example.database.MacroEntity
import com.example.model.AppSettings
import com.example.model.FloatingButtonConfig
import com.example.model.GameProfile
import com.example.model.GameProfileButtonSnapshot
import com.example.model.MacroData
import com.example.model.MacroJsonSerializer
import com.example.overlay.OverlayLayoutSafety
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

class MacroRepository(
    private val macroDao: MacroDao,
    private val floatingButtonDao: FloatingButtonDao,
    private val database: AppDatabase? = null,
    private val gameProfileDao: GameProfileDao? = database?.gameProfileDao()
) {
    val allMacros: Flow<List<MacroData>> = macroDao.observeAllMacros().map { list ->
        list.map { it.toDomain() }
    }

    val recentMacros: Flow<List<MacroData>> = macroDao.observeRecentMacros(6).map { list ->
        list.map { it.toDomain() }
    }

    val allFloatingButtons: Flow<List<FloatingButtonConfig>> =
        floatingButtonDao.observeAllButtons().map { list -> list.map { it.toDomain() } }

    val enabledFloatingButtons: Flow<List<FloatingButtonConfig>> =
        floatingButtonDao.observeEnabledButtons().map { list -> list.map { it.toDomain() } }

    val allGameProfiles: Flow<List<GameProfile>> =
        gameProfileDao?.observeAllProfiles()?.map { list -> list.map { it.toDomain() } }
            ?: flowOf(emptyList())

    fun observeMacro(id: Long): Flow<MacroData?> =
        macroDao.observeMacroById(id).map { it?.toDomain() }

    suspend fun getMacroById(id: Long): MacroData? =
        macroDao.getMacroById(id)?.toDomain()

    suspend fun saveMacro(macro: MacroData): Long {
        val now = System.currentTimeMillis()
        val updated = macro.copy(
            name = macro.name.trim().ifEmpty { "Untitled Macro" },
            updatedAt = now,
            createdAt = if (macro.id == 0L) now else macro.createdAt
        )
        return macroDao.insertMacro(MacroEntity.fromDomain(updated))
    }

    suspend fun updateMacro(macro: MacroData) {
        val updated = macro.copy(
            name = macro.name.trim().ifEmpty { "Untitled Macro" },
            updatedAt = System.currentTimeMillis()
        )
        macroDao.updateMacro(MacroEntity.fromDomain(updated))
    }

    suspend fun renameMacro(id: Long, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        macroDao.renameMacro(id, clean, System.currentTimeMillis())
    }

    suspend fun duplicateMacro(id: Long): Long? {
        val existing = macroDao.getMacroById(id)?.toDomain() ?: return null
        val now = System.currentTimeMillis()
        val copy = existing.copy(
            id = 0L,
            name = "${existing.name} (Copy)",
            createdAt = now,
            updatedAt = now,
            lastPlayedAt = null
        )
        return macroDao.insertMacro(MacroEntity.fromDomain(copy))
    }

    suspend fun deleteMacro(id: Long) {
        val op: suspend () -> Unit = {
            floatingButtonDao.clearMacroAssignment(id)
            macroDao.deleteMacroById(id)
        }
        if (database != null) {
            database.withTransaction { op() }
        } else {
            op()
        }
    }

    suspend fun deleteMacros(ids: Collection<Long>): Int {
        val uniqueIds = ids.filter { it > 0L }.distinct()
        if (uniqueIds.isEmpty()) return 0
        val op: suspend () -> Unit = {
            uniqueIds.forEach { id ->
                floatingButtonDao.clearMacroAssignment(id)
                macroDao.deleteMacroById(id)
            }
        }
        if (database != null) {
            database.withTransaction { op() }
        } else {
            op()
        }
        return uniqueIds.size
    }

    suspend fun markPlayed(id: Long) {
        macroDao.markMacroPlayed(id, System.currentTimeMillis())
    }

    suspend fun exportAllMacrosJson(): String {
        val macros = macroDao.getAllMacrosOnce().map { it.toDomain() }
        return MacroJsonSerializer.exportMacrosToJson(macros)
    }

    suspend fun exportMacrosJson(ids: Collection<Long>): String {
        val idSet = ids.toSet()
        val macros = macroDao.getAllMacrosOnce()
            .filter { it.id in idSet }
            .map { it.toDomain() }
        require(macros.isNotEmpty()) { "No matching macros selected for export." }
        return MacroJsonSerializer.exportMacrosToJson(macros)
    }

    suspend fun exportMacroJson(id: Long): String? {
        val macro = macroDao.getMacroById(id)?.toDomain() ?: return null
        return MacroJsonSerializer.exportSingleMacroToJson(macro)
    }

    suspend fun importMacrosFromJson(json: String): Result<Int> {
        val parsed = MacroJsonSerializer.importMacrosFromJson(json)
        return parsed.map { list ->
            val now = System.currentTimeMillis()
            val entities = list.mapIndexed { index, macro ->
                MacroEntity.fromDomain(
                    macro.copy(
                        id = 0L,
                        createdAt = now + index,
                        updatedAt = now + index
                    )
                )
            }
            if (database != null) {
                database.withTransaction {
                    macroDao.insertMacros(entities)
                }
            } else {
                entities.forEach { macroDao.insertMacro(it) }
            }
            list.size
        }
    }

    suspend fun getAllFloatingButtonsOnce(): List<FloatingButtonConfig> {
        return floatingButtonDao.getAllButtonsOnce().map { it.toDomain() }
    }

    suspend fun saveFloatingButton(config: FloatingButtonConfig): Long {
        return floatingButtonDao.insertButton(FloatingButtonEntity.fromDomain(config))
    }

    suspend fun updateFloatingButton(config: FloatingButtonConfig) {
        floatingButtonDao.updateButton(FloatingButtonEntity.fromDomain(config))
    }

    suspend fun updateFloatingButtonPosition(id: Long, posX: Int, posY: Int) {
        floatingButtonDao.updatePosition(id, posX, posY)
    }

    suspend fun deleteFloatingButton(id: Long) {
        floatingButtonDao.deleteButtonById(id)
    }

    suspend fun resetFloatingButtonPositions(
        settings: AppSettings = AppSettings(),
        screenWidthPx: Int = OverlayLayoutSafety.DEFAULT_SCREEN_WIDTH_PX,
        screenHeightPx: Int = OverlayLayoutSafety.DEFAULT_SCREEN_HEIGHT_PX,
        density: Float = 2.75f
    ) {
        val buttons = floatingButtonDao.getAllButtonsOnce().map { it.toDomain() }
        if (buttons.isEmpty()) return
        val planned = OverlayLayoutSafety.planSafePositionsForButtons(
            buttons = buttons,
            settings = settings,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            density = density
        )
        val op: suspend () -> Unit = {
            planned.forEach { btn ->
                floatingButtonDao.updatePosition(btn.id, btn.posX, btn.posY)
            }
        }
        if (database != null) {
            database.withTransaction { op() }
        } else {
            op()
        }
    }

    // --- Game Profiles ---

    suspend fun getAllGameProfilesOnce(): List<GameProfile> {
        return gameProfileDao?.getAllProfilesOnce()?.map { it.toDomain() }.orEmpty()
    }

    suspend fun createGameProfileFromCurrentSetup(
        name: String,
        settings: AppSettings
    ): Long {
        val dao = gameProfileDao ?: throw IllegalStateException("Game profile store unavailable.")
        val currentButtons = floatingButtonDao.getAllButtonsOnce().map { it.toDomain() }
        val macroIds = currentButtons.mapNotNull { it.macroId }.distinct()
        val snapshots = currentButtons.map { GameProfileButtonSnapshot.fromConfig(it) }
        val now = System.currentTimeMillis()
        val entity = GameProfileEntity.fromDomain(
            GameProfile(
                name = name.trim().ifEmpty { "Game Profile" }.take(40),
                assignedMacroIds = macroIds,
                buttonSnapshots = snapshots,
                defaultSpeed = settings.defaultPlaybackSpeed,
                repeatMode = settings.defaultRepeatMode,
                repeatCount = settings.defaultRepeatCount,
                turboZeroGapEnabled = settings.turboZeroGapEnabled,
                isActive = false,
                createdAt = now,
                updatedAt = now,
                lastActivatedAt = null
            )
        )
        return dao.insertProfile(entity)
    }

    suspend fun saveGameProfile(profile: GameProfile): Long {
        val dao = gameProfileDao ?: throw IllegalStateException("Game profile store unavailable.")
        val now = System.currentTimeMillis()
        val cleaned = profile.copy(
            name = profile.name.trim().ifEmpty { "Game Profile" }.take(40),
            createdAt = if (profile.id == 0L) now else profile.createdAt,
            updatedAt = now
        )
        return dao.insertProfile(GameProfileEntity.fromDomain(cleaned))
    }

    suspend fun captureCurrentSetupIntoProfile(
        profileId: Long,
        settings: AppSettings
    ): Boolean {
        val dao = gameProfileDao ?: return false
        val existing = dao.getProfileById(profileId)?.toDomain() ?: return false
        val currentButtons = floatingButtonDao.getAllButtonsOnce().map { it.toDomain() }
        val updated = existing.copy(
            assignedMacroIds = currentButtons.mapNotNull { it.macroId }.distinct(),
            buttonSnapshots = currentButtons.map { GameProfileButtonSnapshot.fromConfig(it) },
            defaultSpeed = settings.defaultPlaybackSpeed,
            repeatMode = settings.defaultRepeatMode,
            repeatCount = settings.defaultRepeatCount,
            turboZeroGapEnabled = settings.turboZeroGapEnabled,
            updatedAt = System.currentTimeMillis()
        )
        dao.updateProfile(GameProfileEntity.fromDomain(updated))
        return true
    }

    suspend fun renameGameProfile(profileId: Long, newName: String): Boolean {
        val dao = gameProfileDao ?: return false
        val clean = newName.trim().take(40)
        if (clean.isEmpty()) return false
        val op: suspend () -> Boolean = {
            val existing = dao.getProfileById(profileId)?.toDomain()
            if (existing != null) {
                val updated = existing.copy(
                    name = clean,
                    updatedAt = System.currentTimeMillis()
                )
                dao.updateProfile(GameProfileEntity.fromDomain(updated))
                true
            } else {
                false
            }
        }
        return if (database != null) {
            database.withTransaction { op() }
        } else {
            op()
        }
    }

    suspend fun duplicateGameProfile(id: Long): Long? {
        val dao = gameProfileDao ?: return null
        val existing = dao.getProfileById(id)?.toDomain() ?: return null
        val now = System.currentTimeMillis()
        val copy = existing.copy(
            id = 0L,
            name = "${existing.name} (Copy)".take(40),
            isActive = false,
            createdAt = now,
            updatedAt = now,
            lastActivatedAt = null
        )
        return dao.insertProfile(GameProfileEntity.fromDomain(copy))
    }

    suspend fun deleteGameProfile(id: Long) {
        gameProfileDao?.deleteProfileById(id)
    }

    suspend fun activateGameProfile(profileId: Long): GameProfile? {
        val dao = gameProfileDao ?: return null
        val now = System.currentTimeMillis()
        var activated: GameProfile? = null
        val op: suspend () -> Unit = {
            val target = dao.getProfileById(profileId)?.toDomain()
            if (target != null) {
                val existingMacroIds = macroDao.getAllMacrosOnce().map { it.id }.toSet()
                val restoredEntities = target.buttonSnapshots.map { snap ->
                    val cfg = snap.toConfig().let { btn ->
                        if (btn.macroId != null && btn.macroId !in existingMacroIds) {
                            btn.copy(macroId = null)
                        } else {
                            btn
                        }
                    }
                    FloatingButtonEntity.fromDomain(cfg)
                }
                floatingButtonDao.deleteAllButtons()
                if (restoredEntities.isNotEmpty()) {
                    floatingButtonDao.insertButtons(restoredEntities)
                }
                dao.clearActiveFlags()
                dao.markProfileActive(profileId, now)
                activated = target.copy(isActive = true, lastActivatedAt = now, updatedAt = now)
            }
        }
        if (database != null) {
            database.withTransaction { op() }
        } else {
            op()
        }
        return activated
    }
}
