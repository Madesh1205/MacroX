package com.example

import com.example.model.GestureStroke
import com.example.model.MacroData
import com.example.model.MacroJsonSerializer
import com.example.model.TouchPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class Phase1MacroImportBoundsTest {

    @Test
    fun readBoundedUtf8_rejectsOversizedStreamWithoutDrainingEntirePayload() {
        // Virtual 20 MB stream — tracks how many bytes were actually pulled
        val totalStreamBytes = 20 * 1024 * 1024L
        var bytesPulled = 0L
        val giantStream = object : InputStream() {
            override fun read(): Int {
                if (bytesPulled >= totalStreamBytes) return -1
                bytesPulled++
                return 'a'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (bytesPulled >= totalStreamBytes) return -1
                val toRead = minOf(len.toLong(), totalStreamBytes - bytesPulled).toInt()
                b.fill('a'.code.toByte(), off, off + toRead)
                bytesPulled += toRead
                return toRead
            }
        }

        val res = MacroJsonSerializer.readBoundedUtf8(giantStream)
        assertTrue("Oversized stream must fail cleanly", res.isFailure)
        assertTrue(
            "Reader must stop immediately upon exceeding 5 MB cap (pulled=$bytesPulled)",
            bytesPulled <= MacroJsonSerializer.MAX_IMPORT_BYTES + 16_384L
        )
    }

    @Test
    fun readBoundedUtf8_readsValidUtf8PayloadUnderLimit() {
        val sample = """{"schemaVersion":1,"macros":[]}"""
        val res = MacroJsonSerializer.readBoundedUtf8(
            ByteArrayInputStream(sample.toByteArray(Charsets.UTF_8)),
            maxBytes = 1024
        )
        assertTrue(res.isSuccess)
        assertEquals(sample, res.getOrThrow())
    }

    @Test
    fun importMacrosFromJson_rejectsTooManyMacros() {
        val singleStroke = GestureStroke(
            id = "s1",
            fingerId = 0,
            startTimeMs = 0L,
            durationMs = 50L,
            points = listOf(TouchPoint(100f, 100f, 0L))
        )
        val tooMany = (1..(MacroJsonSerializer.MAX_MACROS_PER_IMPORT + 1)).map { idx ->
            MacroData(name = "Macro $idx", strokes = listOf(singleStroke))
        }
        val json = MacroJsonSerializer.exportMacrosToJson(tooMany)
        val result = MacroJsonSerializer.importMacrosFromJson(json)
        assertTrue("Exceeding MAX_MACROS_PER_IMPORT must fail", result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("safety limit") == true)
    }

    @Test
    fun importMacrosFromJson_rejectsTooManyStrokesPerMacro() {
        val strokes = (1..(MacroJsonSerializer.MAX_STROKES_PER_MACRO + 1)).map { idx ->
            GestureStroke(
                id = "s$idx",
                fingerId = 0,
                startTimeMs = idx * 10L,
                durationMs = 10L,
                points = listOf(TouchPoint(50f, 50f, 0L))
            )
        }
        val json = MacroJsonSerializer.exportSingleMacroToJson(
            MacroData(name = "Huge Macro", strokes = strokes)
        )
        val result = MacroJsonSerializer.importMacrosFromJson(json)
        assertTrue("Exceeding MAX_STROKES_PER_MACRO must fail", result.isFailure)
    }

    @Test
    fun importMacrosFromJson_rejectsTooManyPointsInSingleStroke() {
        val points = (0..(MacroJsonSerializer.MAX_POINTS_PER_IMPORTED_STROKE)).map { idx ->
            TouchPoint(x = 100f, y = 200f, relativeTimeMs = idx.toLong())
        }
        val json = MacroJsonSerializer.exportSingleMacroToJson(
            MacroData(
                name = "Dense Stroke",
                strokes = listOf(
                    GestureStroke(
                        id = "s1",
                        fingerId = 0,
                        startTimeMs = 0L,
                        durationMs = 3000L,
                        points = points
                    )
                )
            )
        )
        val result = MacroJsonSerializer.importMacrosFromJson(json)
        assertTrue("Exceeding MAX_POINTS_PER_IMPORTED_STROKE must fail", result.isFailure)
    }

    @Test
    fun importMacrosFromJson_handlesMalformedTruncatedAndDeeplyNestedJsonWithoutCrashing() {
        val inputs = listOf(
            "",
            "   ",
            "{not valid json",
            """{"schemaVersion":1,"macros":[{"name":"CutOff""",
            "[".repeat(5_000) + "]".repeat(5_000),
            """{"macros":"wrong-type"}""",
            "\u0000\u0001\u0002binary-garbage"
        )
        inputs.forEach { bad ->
            val res = MacroJsonSerializer.importMacrosFromJson(bad)
            assertTrue("Malformed input should return Result.failure: ${bad.take(24)}", res.isFailure)
        }
    }
}
