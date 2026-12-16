package com.example.repository

import androidx.room.withTransaction
import com.example.database.AppDatabase
import com.example.database.FloatingButtonDao
import com.example.database.FloatingButtonEntity
import com.example.database.MacroDao
import com.example.database.MacroEntity
import com.example.model.FloatingButtonConfig
import com.example.model.MacroData
import com.example.model.MacroJsonSerializer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class MacroRepository(
    private val macroDao: MacroDao,
    private val floatingButtonDao: FloatingButtonDao,
    private val database: AppDatabase? = null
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

    suspend fun markPlayed(id: Long) {
        macroDao.markMacroPlayed(id, System.currentTimeMillis())
    }

    suspend fun exportAllMacrosJson(): String {
        val macros = macroDao.getAllMacrosOnce().map { it.toDomain() }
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

    suspend fun resetFloatingButtonPositions() {
        val buttons = floatingButtonDao.getAllButtonsOnce()
        buttons.forEachIndexed { index, entity ->
            val x = 48
            val y = 260 + (index * 150)
            floatingButtonDao.updatePosition(entity.id, x, y)
        }
    }
}
