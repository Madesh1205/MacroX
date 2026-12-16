package com.example.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [MacroEntity::class, FloatingButtonEntity::class],
    version = 2,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun macroDao(): MacroDao
    abstract fun floatingButtonDao(): FloatingButtonDao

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

        val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2)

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
