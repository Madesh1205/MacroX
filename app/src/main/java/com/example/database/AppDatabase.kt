package com.example.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [MacroEntity::class, FloatingButtonEntity::class, GameProfileEntity::class],
    version = 3,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun macroDao(): MacroDao
    abstract fun floatingButtonDao(): FloatingButtonDao
    abstract fun gameProfileDao(): GameProfileDao

    companion object {
        const val DATABASE_NAME = "game_macro_database.db"

        /**
         * Explicit data-preserving migration from v1 to v2 (HIGH-04):
         * 1. Adds an index on `floating_buttons(macroId)` for faster lookups and clear assignments.
         * 2. Nulls out any orphaned `floating_buttons.macroId` references whose macro was deleted
         *    without dropping or modifying any valid user macro or floating button rows.
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_floating_buttons_macroId` ON `floating_buttons` (`macroId`)"
                )
                db.execSQL(
                    "UPDATE `floating_buttons` SET `macroId` = NULL WHERE `macroId` IS NOT NULL AND `macroId` NOT IN (SELECT `id` FROM `macros`)"
                )
            }
        }

        /**
         * Explicit data-preserving migration from v2 to v3:
         * 1. Adds `triggerMode` column to `floating_buttons` defaulting to `FOLLOW_MACRO`.
         * 2. Creates `game_profiles` table + active index without touching existing macros or buttons.
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `floating_buttons` ADD COLUMN `triggerMode` TEXT NOT NULL DEFAULT 'FOLLOW_MACRO'"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `game_profiles` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `assignedMacroIdsJson` TEXT NOT NULL,
                        `buttonSnapshotsJson` TEXT NOT NULL,
                        `defaultSpeed` REAL NOT NULL,
                        `repeatMode` TEXT NOT NULL,
                        `repeatCount` INTEGER NOT NULL,
                        `turboZeroGapEnabled` INTEGER NOT NULL,
                        `isActive` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `lastActivatedAt` INTEGER
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_game_profiles_isActive` ON `game_profiles` (`isActive`)"
                )
            }
        }

        val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3)

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
