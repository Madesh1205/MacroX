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
    fun exportedSchemaSnapshots_existForV1AndV2() {
        val schemaDir = findSchemaDir()
        val v1 = File(schemaDir, "1.json")
        val v2 = File(schemaDir, "2.json")
        assertTrue("v1 schema snapshot must be committed at ${v1.path}", v1.isFile)
        assertTrue("v2 schema snapshot must be committed at ${v2.path}", v2.isFile)

        val v1Text = v1.readText(Charsets.UTF_8)
        val v2Text = v2.readText(Charsets.UTF_8)
        assertTrue(v1Text.contains("\"version\": 1"))
        assertTrue(v2Text.contains("\"version\": 2"))
        assertTrue(v2Text.contains("index_floating_buttons_macroId"))
    }

    @Test
    fun migration1To2_preservesAllUserMacrosAndButtonsAddsIndexAndCleansOrphanedMacroRef() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_1_2_test_${System.nanoTime()}.db"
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
                    1L, "Legacy Combo", "Preserved across v1->v2", strokesJson,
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

        // 2. Open with Room v2 + explicit ALL_MIGRATIONS (NO destructive fallback!)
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
            assertEquals("Preserved across v1->v2", m.description)
            assertEquals(2.5f, m.defaultSpeed, 0.001f)
            assertEquals(RepeatMode.COUNT, m.repeatMode)
            assertEquals(3, m.repeatCount)
            assertEquals(2, m.strokes.size)

            val buttons = migratedDb.floatingButtonDao().getAllButtonsOnce()
            assertEquals("All 3 floating buttons must be preserved", 3, buttons.size)
            assertEquals(1L, buttons[0].macroId)
            assertNull("Orphaned macroId=999 must be cleaned to NULL", buttons[1].macroId)
            assertNull(buttons[2].macroId)

            // Verify new index exists in sqlite_master
            val cursor = migratedDb.openHelper.readableDatabase.query(
                "SELECT name FROM sqlite_master WHERE type='index' AND name='index_floating_buttons_macroId'"
            )
            cursor.use {
                assertTrue("index_floating_buttons_macroId must exist after v1->v2", it.moveToFirst())
            }

            // 3. Verify transactional deleteMacro and batch import via MacroRepository
            val repo = MacroRepository(
                macroDao = migratedDb.macroDao(),
                floatingButtonDao = migratedDb.floatingButtonDao(),
                database = migratedDb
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

    private fun findSchemaDir(): File {
        val candidates = listOf(
            File("schemas/com.example.database.AppDatabase"),
            File("app/schemas/com.example.database.AppDatabase")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate Room schema directory in ${File(".").absolutePath}")
    }
}
