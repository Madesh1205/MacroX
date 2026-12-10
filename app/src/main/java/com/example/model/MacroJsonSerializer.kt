package com.example.model

import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

/**
 * Handles deterministic JSON serialization and validation for both Room persistence
 * and user-facing macro JSON import/export.
 */
object MacroJsonSerializer {

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val strokeListType = Types.newParameterizedType(List::class.java, GestureStroke::class.java)
    private val strokeListAdapter = moshi.adapter<List<GestureStroke>>(strokeListType)
    private val envelopeAdapter = moshi.adapter(MacroExportEnvelope::class.java).indent("  ")
    private val singleMacroAdapter = moshi.adapter(MacroData::class.java).indent("  ")

    fun strokesToJson(strokes: List<GestureStroke>): String {
        return strokeListAdapter.toJson(strokes)
    }

    fun strokesFromJson(json: String): List<GestureStroke> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            strokeListAdapter.fromJson(json).orEmpty()
        }.getOrElse { emptyList() }
    }

    fun exportMacrosToJson(macros: List<MacroData>): String {
        val sanitized = macros.map { it.copy(id = 0L) }
        val envelope = MacroExportEnvelope(
            schemaVersion = MacroExportEnvelope.CURRENT_SCHEMA_VERSION,
            exportedAt = System.currentTimeMillis(),
            macros = sanitized
        )
        return envelopeAdapter.toJson(envelope)
    }

    fun exportSingleMacroToJson(macro: MacroData): String {
        return exportMacrosToJson(listOf(macro))
    }

    fun importMacrosFromJson(rawJson: String): Result<List<MacroData>> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("JSON file is empty."))
        }

        return runCatching {
            val parsedMacros: List<MacroData> = try {
                val envelope = envelopeAdapter.fromJson(trimmed)
                if (envelope != null && envelope.macros.isNotEmpty()) {
                    require(envelope.schemaVersion <= MacroExportEnvelope.CURRENT_SCHEMA_VERSION) {
                        "Unsupported macro schema version: ${envelope.schemaVersion}"
                    }
                    envelope.macros
                } else {
                    val single = singleMacroAdapter.fromJson(trimmed)
                        ?: throw IllegalArgumentException("Unrecognized Game Macro JSON structure.")
                    listOf(single)
                }
            } catch (envelopeError: Exception) {
                // Fallback: try parsing a bare MacroData object
                val single = singleMacroAdapter.fromJson(trimmed)
                    ?: throw IllegalArgumentException(
                        envelopeError.message ?: "Invalid macro JSON format."
                    )
                listOf(single)
            }

            require(parsedMacros.isNotEmpty()) { "No macros found in JSON file." }

            parsedMacros.map { validateAndNormalizeMacro(it) }
        }
    }

    fun validateAndNormalizeMacro(macro: MacroData): MacroData {
        val cleanName = macro.name.trim().ifEmpty { "Imported Macro" }.take(64)
        val cleanWidth = macro.recordedWidth.coerceIn(240, 8192)
        val cleanHeight = macro.recordedHeight.coerceIn(240, 8192)
        val cleanSpeed = (if (macro.defaultSpeed.isFinite()) macro.defaultSpeed else 1.0f).coerceIn(0.25f, 4.0f)
        val cleanRepeatCount = macro.repeatCount.coerceIn(1, 9999)

        val validStrokes = macro.strokes.mapIndexed { idx, stroke ->
            require(stroke.points.isNotEmpty()) {
                "Stroke #${idx + 1} in '$cleanName' has no touch points."
            }
            require(stroke.startTimeMs >= 0L) {
                "Stroke #${idx + 1} in '$cleanName' has a negative start timestamp."
            }
            val cleanDuration = stroke.durationMs.coerceIn(1L, 60_000L)
            val cleanPoints = stroke.points.map { pt ->
                require(pt.x.isFinite() && pt.y.isFinite()) {
                    "Stroke #${idx + 1} in '$cleanName' contains invalid coordinates."
                }
                TouchPoint(
                    x = pt.x.coerceIn(0f, cleanWidth.toFloat()),
                    y = pt.y.coerceIn(0f, cleanHeight.toFloat()),
                    relativeTimeMs = pt.relativeTimeMs.coerceIn(0L, cleanDuration)
                )
            }
            stroke.copy(
                id = stroke.id.ifBlank { "stroke_$idx" },
                fingerId = stroke.fingerId.coerceIn(0, 9),
                durationMs = cleanDuration,
                points = cleanPoints
            )
        }.sortedBy { it.startTimeMs }

        return macro.copy(
            id = 0L,
            name = cleanName,
            description = macro.description.trim().take(240),
            strokes = validStrokes,
            recordedWidth = cleanWidth,
            recordedHeight = cleanHeight,
            defaultSpeed = cleanSpeed,
            repeatCount = cleanRepeatCount,
            updatedAt = System.currentTimeMillis()
        )
    }
}
