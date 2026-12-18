package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.database.AppDatabase
import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.model.MacroJsonSerializer
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.repository.MacroRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppDatabaseMigrationTest {

    @Test
    fun exportedSchemaSnapshots_existForV1V2AndV3() {
        val schemaDir = findSchemaDir()
        val v1 = File(schemaDir, "1.json")
        val v2 = File(schemaDir, "2.json")
        val v3 = File(schemaDir, "3.json")
        assertTrue("v1 schema snapshot must be committed at ${v1.path}", v1.isFile)
        assertTrue("v2 schema snapshot must be committed at ${v2.path}", v2.isFile)
        assertTrue("v3 schema snapshot must be committed at ${v3.path}", v3.isFile)

        val v1Text = v1.readText(Charsets.UTF_8)
        val v2Text = v2.readText(Charsets.UTF_8)
        val v3Text = v3.readText(Charsets.UTF_8)
        assertTrue(v1Text.contains("\"version\": 1"))
        assertTrue(v2Text.contains("\"version\": 2"))
        assertTrue(v2Text.contains("index_floating_buttons_macroId"))
        assertTrue(v3Text.contains("\"version\": 3"))
        assertTrue(v3Text.contains("triggerMode"))
        assertTrue(v3Text.contains("game_profiles"))
        assertTrue(v3Text.contains("index_game_profiles_isActive"))
    }

    @Test
    fun migration1To3_preservesAllUserMacrosAndButtonsAddsIndexTriggerModeAndGameProfiles() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_1_3_test_${System.nanoTime()}.db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        val strokesJson = MacroJsonSerializer.strokesToJson(
            listOf(
                GestureStroke(
                    id = "s-1",
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 120L,
                    points = listOf(TouchPoint(100f, 200f, 0L), TouchPoint(300f, 400f, 120L)),
                    gestureType = GestureType.SWIPE
                ),
                GestureStroke(
                    id = "s-2",
                    fingerId = 1,
                    startTimeMs = 40L,
                    durationMs = 50L,
                    points = listOf(TouchPoint(800f, 1600f, 0L)),
                    gestureType = GestureType.TAP
                )
            )
        )

        // 1. Seed a genuine v1 SQLite database matching exact 1.json DDL & room_master_table hash
        val v1Db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            v1Db.execSQL(
                "CREATE TABLE IF NOT EXISTS `macros` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, `strokesJson` TEXT NOT NULL, `recordedWidth` INTEGER NOT NULL, `recordedHeight` INTEGER NOT NULL, `recordedOrientation` INTEGER NOT NULL, `defaultSpeed` REAL NOT NULL, `repeatMode` TEXT NOT NULL, `repeatCount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `lastPlayedAt` INTEGER)"
            )
            v1Db.execSQL(
                "CREATE TABLE IF NOT EXISTS `floating_buttons` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `macroId` INTEGER, `label` TEXT NOT NULL, `colorArgb` INTEGER NOT NULL, `sizeDp` INTEGER NOT NULL, `alpha` REAL NOT NULL, `posX` INTEGER NOT NULL, `posY` INTEGER NOT NULL, `isEnabled` INTEGER NOT NULL)"
            )
            v1Db.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)"
            )
            v1Db.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '2030a6998cbdedf7d743577d8cb49df7')"
            )
            v1Db.execSQL(
                "INSERT INTO macros (id, name, description, strokesJson, recordedWidth, recordedHeight, recordedOrientation, defaultSpeed, repeatMode, repeatCount, createdAt, updatedAt, lastPlayedAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(
                    1L, "Legacy Combo", "Preserved across v1->v3", strokesJson,
                    1080, 2400, 1, 2.5f, RepeatMode.COUNT.name, 3, 1000L, 2000L, 3000L
                )
            )
            // Button 1: assigned to existing macro #1
            v1Db.execSQL(
                "INSERT INTO floating_buttons (id, macroId, label, colorArgb, sizeDp, alpha, posX, posY, isEnabled) VALUES (1, 1, 'ATK', 4288371967, 56, 0.9, 120, 340, 1)"
            )
            // Button 2: orphaned reference to deleted macro #999
            v1Db.execSQL(
                "INSERT INTO floating_buttons (id, macroId, label, colorArgb, sizeDp, alpha, posX, posY, isEnabled) VALUES (2, 999, 'ORPHAN', 4288371967, 56, 0.9, 240, 340, 1)"
            )
            // Button 3: unassigned (NULL)
            v1Db.execSQL(
                "INSERT INTO floating_buttons (id, macroId, label, colorArgb, sizeDp, alpha, posX, posY, isEnabled) VALUES (3, NULL, 'EMPTY', 4288371967, 56, 0.9, 360, 340, 0)"
            )
            v1Db.version = 1
        } finally {
            v1Db.close()
        }

        // 2. Open with Room v3 + explicit ALL_MIGRATIONS (NO destructive fallback!)
        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val macros = migratedDb.macroDao().getAllMacrosOnce()
            assertEquals("Existing v1 macro must be preserved", 1, macros.size)
            val m = macros.single().toDomain()
            assertEquals(1L, m.id)
            assertEquals("Legacy Combo", m.name)
            assertEquals("Preserved across v1->v3", m.description)
            assertEquals(2.5f, m.defaultSpeed, 0.001f)
            assertEquals(RepeatMode.COUNT, m.repeatMode)
            assertEquals(3, m.repeatCount)
            assertEquals(2, m.strokes.size)

            val buttons = migratedDb.floatingButtonDao().getAllButtonsOnce()
            assertEquals("All 3 floating buttons must be preserved", 3, buttons.size)
            assertEquals(1L, buttons[0].macroId)
            assertEquals("FOLLOW_MACRO", buttons[0].triggerMode)
            assertNull("Orphaned macroId=999 must be cleaned to NULL", buttons[1].macroId)
            assertNull(buttons[2].macroId)

            // Verify new indexes exist in sqlite_master
            migratedDb.openHelper.readableDatabase.query(
                "SELECT name FROM sqlite_master WHERE type='index' AND name IN ('index_floating_buttons_macroId', 'index_game_profiles_isActive')"
            ).use { cursor ->
                val indexNames = buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
                assertTrue(indexNames.contains("index_floating_buttons_macroId"))
                assertTrue(indexNames.contains("index_game_profiles_isActive"))
            }

            // 3. Verify transactional deleteMacro and batch import via MacroRepository
            val repo = MacroRepository(
                macroDao = migratedDb.macroDao(),
                floatingButtonDao = migratedDb.floatingButtonDao(),
                database = migratedDb,
                gameProfileDao = migratedDb.gameProfileDao()
            )
            val importPayload = MacroJsonSerializer.exportMacrosToJson(
                listOf(
                    MacroData(
                        name = "Batch A",
                        strokes = listOf(GestureStroke("a1", 0, 0L, 40L, listOf(TouchPoint(10f, 10f, 0L))))
                    ),
                    MacroData(
                        name = "Batch B",
                        strokes = listOf(GestureStroke("b1", 0, 0L, 40L, listOf(TouchPoint(20f, 20f, 0L))))
                    )
                )
            )
            val importRes = repo.importMacrosFromJson(importPayload)
            assertTrue(importRes.isSuccess)
            assertEquals(2, importRes.getOrThrow())
            assertEquals(3, migratedDb.macroDao().getAllMacrosOnce().size)

            // Deleting macro #1 must atomically unassign button #1 and delete macro #1
            repo.deleteMacro(1L)
            assertNull(migratedDb.macroDao().getMacroById(1L))
            val btn1AfterDelete = migratedDb.floatingButtonDao().getAllButtonsOnce().first { it.id == 1L }
            assertNull("Button assignment must be cleared atomically when macro is deleted", btn1AfterDelete.macroId)
            assertNotNull(btn1AfterDelete)
        } finally {
            migratedDb.close()
            dbFile.delete()
        }
    }

    @Test
    fun migration2To3_preservesV2DataAddsTriggerModeAndGameProfiles() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_2_3_test_${System.nanoTime()}.db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        val strokesJson = MacroJsonSerializer.strokesToJson(
            listOf(GestureStroke("s-v2", 0, 0L, 60L, listOf(TouchPoint(250f, 500f, 0L))))
        )

        val v2Db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            v2Db.execSQL(
                "CREATE TABLE IF NOT EXISTS `macros` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, `strokesJson` TEXT NOT NULL, `recordedWidth` INTEGER NOT NULL, `recordedHeight` INTEGER NOT NULL, `recordedOrientation` INTEGER NOT NULL, `defaultSpeed` REAL NOT NULL, `repeatMode` TEXT NOT NULL, `repeatCount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `lastPlayedAt` INTEGER)"
            )
            v2Db.execSQL(
                "CREATE TABLE IF NOT EXISTS `floating_buttons` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `macroId` INTEGER, `label` TEXT NOT NULL, `colorArgb` INTEGER NOT NULL, `sizeDp` INTEGER NOT NULL, `alpha` REAL NOT NULL, `posX` INTEGER NOT NULL, `posY` INTEGER NOT NULL, `isEnabled` INTEGER NOT NULL)"
            )
            v2Db.execSQL("CREATE INDEX IF NOT EXISTS `index_floating_buttons_macroId` ON `floating_buttons` (`macroId`)")
            v2Db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            v2Db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '2030a6998cbdedf7d743577d8cb49df7')")
            v2Db.execSQL(
                "INSERT INTO macros (id, name, description, strokesJson, recordedWidth, recordedHeight, recordedOrientation, defaultSpeed, repeatMode, repeatCount, createdAt, updatedAt, lastPlayedAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(10L, "v2 Macro", "Kept in v3", strokesJson, 1080, 2400, 1, 1.5f, RepeatMode.ONCE.name, 1, 500L, 600L, null)
            )
            v2Db.execSQL(
                "INSERT INTO floating_buttons (id, macroId, label, colorArgb, sizeDp, alpha, posX, posY, isEnabled) VALUES (5, 10, 'B5', 4288371967, 56, 0.95, 140, 500, 1)"
            )
            v2Db.version = 2
        } finally {
            v2Db.close()
        }

        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val m = migratedDb.macroDao().getMacroById(10L)?.toDomain()
            assertNotNull(m)
            assertEquals("v2 Macro", m!!.name)
            val b = migratedDb.floatingButtonDao().getAllButtonsOnce().single()
            assertEquals(5L, b.id)
            assertEquals("FOLLOW_MACRO", b.triggerMode)
            assertEquals(0, migratedDb.gameProfileDao().getAllProfilesOnce().size)
        } finally {
            migratedDb.close()
            dbFile.delete()
        }
    }

    @Test
    fun migration1To3_preservesRealisticMultiMacroV138DatasetAndProfileDeletionKeepsMacros() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_realistic_v138_${System.nanoTime()}.db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        val tapJson = MacroJsonSerializer.strokesToJson(
            listOf(GestureStroke("tap1", 0, 0L, 45L, listOf(TouchPoint(540f, 1200f, 0L)), GestureType.TAP))
        )
        val swipeJson = MacroJsonSerializer.strokesToJson(
            listOf(
                GestureStroke(
                    "swipe1", 0, 0L, 260L,
                    listOf(TouchPoint(200f, 800f, 0L), TouchPoint(850f, 800f, 260L)),
                    GestureType.SWIPE
                )
            )
        )
        val holdJson = MacroJsonSerializer.strokesToJson(
            listOf(
                GestureStroke(
                    "hold1", 0, 0L, 900L,
                    listOf(TouchPoint(720f, 1800f, 0L), TouchPoint(720f, 1800f, 900L)),
                    GestureType.LONG_PRESS
                )
            )
        )

        val v1Db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            v1Db.execSQL(
                "CREATE TABLE IF NOT EXISTS `macros` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, `strokesJson` TEXT NOT NULL, `recordedWidth` INTEGER NOT NULL, `recordedHeight` INTEGER NOT NULL, `recordedOrientation` INTEGER NOT NULL, `defaultSpeed` REAL NOT NULL, `repeatMode` TEXT NOT NULL, `repeatCount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `lastPlayedAt` INTEGER)"
            )
            v1Db.execSQL(
                "CREATE TABLE IF NOT EXISTS `floating_buttons` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `macroId` INTEGER, `label` TEXT NOT NULL, `colorArgb` INTEGER NOT NULL, `sizeDp` INTEGER NOT NULL, `alpha` REAL NOT NULL, `posX` INTEGER NOT NULL, `posY` INTEGER NOT NULL, `isEnabled` INTEGER NOT NULL)"
            )
            v1Db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            v1Db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '2030a6998cbdedf7d743577d8cb49df7')")

            v1Db.execSQL(
                "INSERT INTO macros (id, name, description, strokesJson, recordedWidth, recordedHeight, recordedOrientation, defaultSpeed, repeatMode, repeatCount, createdAt, updatedAt, lastPlayedAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(1L, "Quick Tap", "v1.3.8 tap", tapJson, 1080, 2400, 1, 1.0f, RepeatMode.ONCE.name, 1, 100L, 100L, null)
            )
            v1Db.execSQL(
                "INSERT INTO macros (id, name, description, strokesJson, recordedWidth, recordedHeight, recordedOrientation, defaultSpeed, repeatMode, repeatCount, createdAt, updatedAt, lastPlayedAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(2L, "Loot Swipe", "v1.3.8 swipe", swipeJson, 1080, 2400, 2, 1.75f, RepeatMode.INFINITE.name, 1, 200L, 250L, 300L)
            )
            v1Db.execSQL(
                "INSERT INTO macros (id, name, description, strokesJson, recordedWidth, recordedHeight, recordedOrientation, defaultSpeed, repeatMode, repeatCount, createdAt, updatedAt, lastPlayedAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(3L, "Fire Hold", "v1.3.8 hold", holdJson, 1080, 2400, 1, 3.0f, RepeatMode.HOLD_TO_REPEAT.name, 1, 300L, 400L, 500L)
            )

            v1Db.execSQL("INSERT INTO floating_buttons (id, macroId, label, colorArgb, sizeDp, alpha, posX, posY, isEnabled) VALUES (10, 1, 'T', 4288371967, 52, 0.9, 100, 300, 1)")
            v1Db.execSQL("INSERT INTO floating_buttons (id, macroId, label, colorArgb, sizeDp, alpha, posX, posY, isEnabled) VALUES (11, 2, 'S', 4288371967, 56, 0.85, 220, 400, 0)")
            v1Db.execSQL("INSERT INTO floating_buttons (id, macroId, label, colorArgb, sizeDp, alpha, posX, posY, isEnabled) VALUES (12, 3, 'H', 4288371967, 64, 1.0, 340, 500, 1)")
            v1Db.version = 1
        } finally {
            v1Db.close()
        }

        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MacroRepository(
                macroDao = migratedDb.macroDao(),
                floatingButtonDao = migratedDb.floatingButtonDao(),
                database = migratedDb,
                gameProfileDao = migratedDb.gameProfileDao()
            )
            val macros = migratedDb.macroDao().getAllMacrosOnce().map { it.toDomain() }
            assertEquals(3, macros.size)
            assertEquals(RepeatMode.HOLD_TO_REPEAT, macros.first { it.id == 3L }.repeatMode)
            assertEquals(3.0f, macros.first { it.id == 3L }.defaultSpeed, 0.001f)

            val buttons = repo.getAllFloatingButtonsOnce()
            assertEquals(3, buttons.size)
            assertEquals(1L, buttons.first { it.id == 10L }.macroId)
            assertEquals(false, buttons.first { it.id == 11L }.isEnabled)
            assertEquals(3L, buttons.first { it.id == 12L }.macroId)

            // Create and then delete a GameProfile; underlying macros must remain completely intact!
            val profileId = repo.createGameProfileFromCurrentSetup("Shooter", com.example.model.AppSettings())
            assertTrue(profileId > 0L)
            repo.deleteGameProfile(profileId)
            assertEquals("Deleting a GameProfile must never delete macros", 3, migratedDb.macroDao().getAllMacrosOnce().size)
        } finally {
            migratedDb.close()
            dbFile.delete()
        }
    }

    private fun findSchemaDir(): File {
        val candidates = listOf(
            File("schemas/com.example.database.AppDatabase"),
            File("app/schemas/com.example.database.AppDatabase")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate Room schema directory in ${File(".").absolutePath}")
    }
}
