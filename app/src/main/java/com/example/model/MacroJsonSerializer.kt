package com.example.model

import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Handles deterministic JSON serialization and bounded validation for both Room persistence
 * and user-facing macro JSON import/export (HIGH-06).
 */
object MacroJsonSerializer {

    /** Hard byte cap (5 MB) for user-selected macro JSON imports to prevent OOM crashes. */
    const val MAX_IMPORT_BYTES: Int = 5 * 1024 * 1024
    const val MAX_MACROS_PER_IMPORT: Int = 200
    const val MAX_STROKES_PER_MACRO: Int = 500
    const val MAX_POINTS_PER_IMPORTED_STROKE: Int = 2_000
    const val MAX_TOTAL_POINTS_PER_IMPORT: Int = 50_000

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val strokeListType = Types.newParameterizedType(List::class.java, GestureStroke::class.java)
    private val strokeListAdapter = moshi.adapter<List<GestureStroke>>(strokeListType)
    private val profileButtonsType =
        Types.newParameterizedType(List::class.java, GameProfileButtonSnapshot::class.java)
    private val profileButtonsAdapter = moshi.adapter<List<GameProfileButtonSnapshot>>(profileButtonsType)
    private val longListType = Types.newParameterizedType(List::class.java, Long::class.javaObjectType)
    private val longListAdapter = moshi.adapter<List<Long>>(longListType)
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

    fun profileButtonsToJson(buttons: List<GameProfileButtonSnapshot>): String {
        return profileButtonsAdapter.toJson(buttons)
    }

    fun profileButtonsFromJson(json: String): List<GameProfileButtonSnapshot> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            profileButtonsAdapter.fromJson(json).orEmpty()
        }.getOrElse { emptyList() }
    }

    fun macroIdsToJson(ids: List<Long>): String {
        return longListAdapter.toJson(ids.distinct())
    }

    fun macroIdsFromJson(json: String): List<Long> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            longListAdapter.fromJson(json).orEmpty().filter { it > 0L }.distinct()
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

    /**
     * Reads UTF-8 text from [inputStream] strictly up to [maxBytes] in bounded chunks.
     * Fails fast without allocating unbounded memory if the file exceeds [maxBytes].
     */
    fun readBoundedUtf8(
        inputStream: InputStream,
        maxBytes: Int = MAX_IMPORT_BYTES
    ): Result<String> {
        val limit = maxBytes.coerceAtLeast(1)
        return runCatching {
            val out = ByteArrayOutputStream(minOf(limit, 32 * 1024))
            val buffer = ByteArray(8 * 1024)
            var totalRead = 0L
            while (true) {
                val read = inputStream.read(buffer)
                if (read < 0) break
                totalRead += read
                if (totalRead > limit.toLong()) {
                    val limitMb = (limit / (1024.0 * 1024.0))
                    val formattedLimit = if (limit >= 1024 * 1024) {
                        String.format(java.util.Locale.US, "%.1f MB", limitMb)
                    } else {
                        "$limit bytes"
                    }
                    throw IllegalArgumentException(
                        "Macro JSON file exceeds the $formattedLimit import safety limit."
                    )
                }
                out.write(buffer, 0, read)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    fun importMacrosFromJson(rawJson: String): Result<List<MacroData>> {
        if (rawJson.length > MAX_IMPORT_BYTES ||
            rawJson.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES
        ) {
            return Result.failure(
                IllegalArgumentException("Macro JSON payload exceeds the 5.0 MB import safety limit.")
            )
        }

        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("JSON file is empty."))
        }

        return try {
            val parsedMacros: List<MacroData> = try {
                val envelope = envelopeAdapter.fromJson(trimmed)
                if (envelope != null && envelope.macros.isNotEmpty()) {
                    require(envelope.schemaVersion in 1..MacroExportEnvelope.CURRENT_SCHEMA_VERSION) {
                        "Unsupported macro schema version: ${envelope.schemaVersion}"
                    }
                    envelope.macros
                } else {
                    val single = singleMacroAdapter.fromJson(trimmed)
                        ?: throw IllegalArgumentException("Unrecognized MacroX JSON structure.")
                    listOf(single)
                }
            } catch (envelopeError: Exception) {
                if (envelopeError is IllegalArgumentException &&
                    envelopeError.message?.startsWith("Unsupported macro schema version") == true
                ) {
                    throw envelopeError
                }
                // Fallback: try parsing a bare MacroData object
                val single = singleMacroAdapter.fromJson(trimmed)
                    ?: throw IllegalArgumentException(
                        envelopeError.message ?: "Invalid macro JSON format."
                    )
                listOf(single)
            }

            require(parsedMacros.isNotEmpty()) { "No macros found in JSON file." }
            require(parsedMacros.size <= MAX_MACROS_PER_IMPORT) {
                "Import contains ${parsedMacros.size} macros, exceeding the safety limit of $MAX_MACROS_PER_IMPORT."
            }

            var totalPoints = 0
            val validated = parsedMacros.map { macro ->
                val normalized = validateAndNormalizeMacro(macro)
                for (stroke in normalized.strokes) {
                    totalPoints += stroke.points.size
                    require(totalPoints <= MAX_TOTAL_POINTS_PER_IMPORT) {
                        "Import exceeds the safety limit of $MAX_TOTAL_POINTS_PER_IMPORT total touch points."
                    }
                }
                normalized
            }
            Result.success(validated)
        } catch (e: JsonDataException) {
            Result.failure(IllegalArgumentException("Malformed macro JSON data: ${e.message ?: "invalid fields"}"))
        } catch (e: JsonEncodingException) {
            Result.failure(IllegalArgumentException("Corrupted or truncated JSON syntax: ${e.message ?: "invalid syntax"}"))
        } catch (e: EOFException) {
            Result.failure(IllegalArgumentException("Unexpected end of JSON file."))
        } catch (e: IOException) {
            Result.failure(IllegalArgumentException("Unable to parse JSON input: ${e.message ?: "I/O error"}"))
        } catch (e: IllegalArgumentException) {
            Result.failure(e)
        } catch (_: StackOverflowError) {
            Result.failure(IllegalArgumentException("Macro JSON nesting is too deep to parse safely."))
        }
    }

    fun validateAndNormalizeMacro(macro: MacroData): MacroData {
        val cleanName = macro.name.trim().ifEmpty { "Imported Macro" }.take(64)
        val cleanWidth = macro.recordedWidth.coerceIn(240, 8192)
        val cleanHeight = macro.recordedHeight.coerceIn(240, 8192)
        val cleanSpeed = (if (macro.defaultSpeed.isFinite()) macro.defaultSpeed else 1.0f).coerceIn(0.25f, 20.0f)
        val cleanRepeatCount = macro.repeatCount.coerceIn(1, 9999)

        require(macro.strokes.size <= MAX_STROKES_PER_MACRO) {
            "Macro '$cleanName' has ${macro.strokes.size} strokes, exceeding the safety limit of $MAX_STROKES_PER_MACRO."
        }

        val validStrokes = macro.strokes.mapIndexed { idx, stroke ->
            require(stroke.points.isNotEmpty()) {
                "Stroke #${idx + 1} in '$cleanName' has no touch points."
            }
            require(stroke.points.size <= MAX_POINTS_PER_IMPORTED_STROKE) {
                "Stroke #${idx + 1} in '$cleanName' has ${stroke.points.size} points, exceeding the safety limit of $MAX_POINTS_PER_IMPORTED_STROKE."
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
