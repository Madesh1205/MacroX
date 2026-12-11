package com.example

import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.model.MacroJsonSerializer
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroJsonSerializerTest {

    @Test
    fun `export and import round-trip preserves multi-touch macro fidelity`() {
        val original = MacroData(
            id = 42L,
            name = "Apex Recoil Burst",
            description = "2-finger burst and crouch",
            strokes = listOf(
                GestureStroke(
                    id = "stroke-1",
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 240L,
                    points = listOf(
                        TouchPoint(900f, 1800f, 0L),
                        TouchPoint(900f, 1850f, 120L),
                        TouchPoint(900f, 1900f, 240L)
                    ),
                    gestureType = GestureType.SWIPE
                ),
                GestureStroke(
                    id = "stroke-2",
                    fingerId = 1,
                    startTimeMs = 80L,
                    durationMs = 55L,
                    points = listOf(TouchPoint(200f, 1600f, 0L)),
                    gestureType = GestureType.TAP
                )
            ),
            recordedWidth = 1080,
            recordedHeight = 2400,
            defaultSpeed = 1.5f,
            repeatMode = RepeatMode.COUNT,
            repeatCount = 4
        )

        val json = MacroJsonSerializer.exportSingleMacroToJson(original)
        val importedResult = MacroJsonSerializer.importMacrosFromJson(json)

        assertTrue(importedResult.isSuccess)
        val importedList = importedResult.getOrThrow()
        assertEquals(1, importedList.size)

        val imported = importedList.first()
        assertEquals(0L, imported.id) // Reset ID for clean Room insert
        assertEquals("Apex Recoil Burst", imported.name)
        assertEquals(1.5f, imported.defaultSpeed, 0.001f)
        assertEquals(RepeatMode.COUNT, imported.repeatMode)
        assertEquals(4, imported.repeatCount)
        assertEquals(2, imported.strokes.size)
        assertEquals(3, imported.strokes[0].points.size)
        assertEquals(80L, imported.strokes[1].startTimeMs)
        assertEquals(GestureType.SWIPE, imported.strokes[0].gestureType)
    }

    @Test
    fun `import rejects future unsupported schema version`() {
        val badJson = """
            {
              "schemaVersion": 99,
              "exportedAt": 1700000000000,
              "app": "MacroX",
              "macros": [
                {
                  "name": "Future Macro",
                  "strokes": []
                }
              ]
            }
        """.trimIndent()

        val result = MacroJsonSerializer.importMacrosFromJson(badJson)
        assertTrue(result.isFailure)
    }

    @Test
    fun `import rejects stroke with negative start timestamp or empty points`() {
        val invalidMacro = MacroData(
            name = "Broken",
            strokes = listOf(
                GestureStroke(
                    id = "bad",
                    fingerId = 0,
                    startTimeMs = -50L,
                    durationMs = 50L,
                    points = listOf(TouchPoint(10f, 10f, 0L))
                )
            )
        )
        val json = MacroJsonSerializer.exportSingleMacroToJson(invalidMacro)
        val result = MacroJsonSerializer.importMacrosFromJson(json)
        assertTrue(result.isFailure)
    }

    @Test
    fun `strokesToJson and strokesFromJson round-trip cleanly`() {
        val strokes = listOf(
            GestureStroke(
                id = "t1",
                fingerId = 2,
                startTimeMs = 150L,
                durationMs = 500L,
                points = listOf(TouchPoint(50f, 60f, 0L), TouchPoint(50f, 60f, 500L)),
                gestureType = GestureType.LONG_PRESS
            )
        )
        val encoded = MacroJsonSerializer.strokesToJson(strokes)
        val decoded = MacroJsonSerializer.strokesFromJson(encoded)
        assertEquals(1, decoded.size)
        assertEquals(2, decoded[0].fingerId)
        assertEquals(500L, decoded[0].durationMs)
        assertEquals(GestureType.LONG_PRESS, decoded[0].gestureType)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `validateAndNormalizeMacro rejects NaN coordinates`() {
        val badMacro = MacroData(
            name = "Corrupted",
            strokes = listOf(
                GestureStroke(
                    id = "s1",
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 50L,
                    points = listOf(TouchPoint(Float.NaN, 100f, 0L))
                )
            )
        )
        MacroJsonSerializer.validateAndNormalizeMacro(badMacro)
    }

    @Test
    fun `Room entity mappers preserve all macro and floating button persistence fields`() {
        val originalMacro = MacroData(
            id = 7L,
            name = "Persist Test",
            description = "Saved across restarts",
            strokes = listOf(
                GestureStroke(
                    id = "s1",
                    fingerId = 1,
                    startTimeMs = 120L,
                    durationMs = 340L,
                    points = listOf(TouchPoint(412.5f, 900.25f, 0L), TouchPoint(612.5f, 900.25f, 340L)),
                    gestureType = GestureType.SWIPE
                )
            ),
            recordedWidth = 1080,
            recordedHeight = 2400,
            recordedOrientation = 2,
            defaultSpeed = 1.75f,
            repeatMode = RepeatMode.COUNT,
            repeatCount = 5,
            createdAt = 1000L,
            updatedAt = 2000L,
            lastPlayedAt = 3000L
        )
        val roundTrippedMacro = com.example.database.MacroEntity.fromDomain(originalMacro).toDomain()
        assertEquals(originalMacro, roundTrippedMacro)

        val originalBtn = com.example.model.FloatingButtonConfig(
            id = 3L,
            macroId = 7L,
            label = "COMBO",
            colorArgb = 0xFF9B5CFFL,
            sizeDp = 64,
            alpha = 0.85f,
            posX = 320,
            posY = 640,
            isEnabled = true
        )
        val roundTrippedBtn = com.example.database.FloatingButtonEntity.fromDomain(originalBtn).toDomain()
        assertEquals(originalBtn, roundTrippedBtn)
    }

    @Test
    fun `export writes MacroX app metadata while remaining backward-compatible with legacy Game Macro backups`() {
        val macro = MacroData(
            name = "Legacy Compatible",
            strokes = listOf(
                GestureStroke(
                    id = "s1",
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 50L,
                    points = listOf(TouchPoint(500f, 500f, 0L))
                )
            )
        )
        val exported = MacroJsonSerializer.exportSingleMacroToJson(macro)
        assertTrue(exported.contains("\"app\": \"MacroX\""))

        val legacyJson = exported.replace("\"app\": \"MacroX\"", "\"app\": \"Game Macro\"")
        val imported = MacroJsonSerializer.importMacrosFromJson(legacyJson)
        assertTrue(imported.isSuccess)
        assertEquals("Legacy Compatible", imported.getOrThrow().first().name)
    }

    @Test
    fun `export and import preserves 20x high-speed macros without clamping to 4x`() {
        val fastMacro = MacroData(
            name = "20x Emote Burst",
            strokes = listOf(
                GestureStroke(
                    id = "e1",
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 30L,
                    points = listOf(TouchPoint(800f, 400f, 0L))
                )
            ),
            defaultSpeed = 20.0f,
            repeatMode = RepeatMode.INFINITE
        )
        val json = MacroJsonSerializer.exportSingleMacroToJson(fastMacro)
        val imported = MacroJsonSerializer.importMacrosFromJson(json)
        assertTrue(imported.isSuccess)
        assertEquals(20.0f, imported.getOrThrow().first().defaultSpeed, 0.001f)
    }
}
