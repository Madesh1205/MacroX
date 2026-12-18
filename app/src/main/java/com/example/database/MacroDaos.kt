package com.example.database

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MacroDao {
    @Query("SELECT * FROM macros ORDER BY updatedAt DESC")
    fun observeAllMacros(): Flow<List<MacroEntity>>

    @Query("SELECT * FROM macros ORDER BY COALESCE(lastPlayedAt, updatedAt) DESC LIMIT :limit")
    fun observeRecentMacros(limit: Int = 5): Flow<List<MacroEntity>>

    @Query("SELECT * FROM macros WHERE id = :id LIMIT 1")
    fun observeMacroById(id: Long): Flow<MacroEntity?>

    @Query("SELECT * FROM macros WHERE id = :id LIMIT 1")
    suspend fun getMacroById(id: Long): MacroEntity?

    @Query("SELECT * FROM macros ORDER BY updatedAt DESC")
    suspend fun getAllMacrosOnce(): List<MacroEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMacro(macro: MacroEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMacros(macros: List<MacroEntity>): List<Long>

    @Update
    suspend fun updateMacro(macro: MacroEntity)

    @Query("UPDATE macros SET name = :newName, updatedAt = :updatedAt WHERE id = :id")
    suspend fun renameMacro(id: Long, newName: String, updatedAt: Long)

    @Query("UPDATE macros SET lastPlayedAt = :playedAt WHERE id = :id")
    suspend fun markMacroPlayed(id: Long, playedAt: Long)

    @Query("DELETE FROM macros WHERE id = :id")
    suspend fun deleteMacroById(id: Long)
}

@Dao
interface FloatingButtonDao {
    @Query("SELECT * FROM floating_buttons ORDER BY id ASC")
    fun observeAllButtons(): Flow<List<FloatingButtonEntity>>

    @Query("SELECT * FROM floating_buttons WHERE isEnabled = 1 ORDER BY id ASC")
    fun observeEnabledButtons(): Flow<List<FloatingButtonEntity>>

    @Query("SELECT * FROM floating_buttons ORDER BY id ASC")
    suspend fun getAllButtonsOnce(): List<FloatingButtonEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertButton(button: FloatingButtonEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertButtons(buttons: List<FloatingButtonEntity>): List<Long>

    @Update
    suspend fun updateButton(button: FloatingButtonEntity)

    @Query("UPDATE floating_buttons SET posX = :posX, posY = :posY WHERE id = :id")
    suspend fun updatePosition(id: Long, posX: Int, posY: Int)

    @Query("UPDATE floating_buttons SET macroId = NULL WHERE macroId = :macroId")
    suspend fun clearMacroAssignment(macroId: Long)

    @Delete
    suspend fun deleteButton(button: FloatingButtonEntity)

    @Query("DELETE FROM floating_buttons WHERE id = :id")
    suspend fun deleteButtonById(id: Long)

    @Query("DELETE FROM floating_buttons")
    suspend fun deleteAllButtons()
}

@Dao
interface GameProfileDao {
    @Query("SELECT * FROM game_profiles ORDER BY isActive DESC, updatedAt DESC")
    fun observeAllProfiles(): Flow<List<GameProfileEntity>>

    @Query("SELECT * FROM game_profiles ORDER BY isActive DESC, updatedAt DESC")
    suspend fun getAllProfilesOnce(): List<GameProfileEntity>

    @Query("SELECT * FROM game_profiles WHERE id = :id LIMIT 1")
    suspend fun getProfileById(id: Long): GameProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertProfile(profile: GameProfileEntity): Long

    @Update
    suspend fun updateProfile(profile: GameProfileEntity)

    @Query("UPDATE game_profiles SET isActive = 0 WHERE isActive = 1")
    suspend fun clearActiveFlags()

    @Query("UPDATE game_profiles SET isActive = 1, lastActivatedAt = :activatedAt, updatedAt = :activatedAt WHERE id = :id")
    suspend fun markProfileActive(id: Long, activatedAt: Long)

    @Query("DELETE FROM game_profiles WHERE id = :id")
    suspend fun deleteProfileById(id: Long)
}
