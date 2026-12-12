package com.example.direct.protocol

import com.example.direct.DirectPointerPoint
import com.example.direct.DirectTouchEventFrame
import com.example.playback.DispatchBatch
import com.example.playback.ScaledStroke
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Strict command allowlist for the MacroX Direct Helper loopback IPC protocol.
 * No generic shell execution command exists anywhere in this protocol.
 */
enum class DirectIpcCommand {
    PING,
    GET_STATUS,
    START_CAPTURE,
    STOP_CAPTURE,
    INJECT_GESTURE,
    CANCEL_INJECTION,
    SHUTDOWN;

    companion object {
        fun parseOrNull(raw: String?): DirectIpcCommand? {
            if (raw.isNullOrBlank()) return null
            return entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = false) }
        }
    }
}

data class DirectInjectPoint(
    val x: Float,
    val y: Float,
    val relativeTimeMs: Long
)

data class DirectInjectStroke(
    val fingerId: Int,
    val relativeStartTimeMs: Long,
    val durationMs: Long,
    val points: List<DirectInjectPoint>
)

data class DirectInjectPayload(
    val gestureId: String,
    val strokes: List<DirectInjectStroke>
)

data class DirectIpcRequest(
    val command: DirectIpcCommand,
    val token: String,
    val displayWidth: Int = 1080,
    val displayHeight: Int = 2400,
    val displayRotation: Int = 0,
    val injectPayload: DirectInjectPayload? = null
)

sealed class DirectParseResult {
    data class Valid(val request: DirectIpcRequest) : DirectParseResult()
    data class Rejected(val code: String, val reason: String) : DirectParseResult()
}

/**
 * Lightweight, zero-reflection JSON-line protocol codec and validator shared by
 * DirectHelperMain (running via app_process) and DirectEngineClient (running inside MacroX).
 */
object DirectIpcProtocol {
    const val PROTOCOL_VERSION = 1
    const val MAX_FRAME_BYTES = 65_536
    const val MAX_SIMULTANEOUS_POINTERS = 10
    const val MAX_GESTURE_DURATION_MS = 60_000L
    const val MAX_STROKE_POINTS = 512
    const val TOKEN_HEX_LENGTH = 64

    private val secureRandom = SecureRandom()

    /**
     * Generates a fresh 256-bit (32-byte) cryptographically secure random hex token.
     */
    fun generateSessionToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(64)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    /**
     * Constant-time token verification to avoid timing side channels.
     */
    fun verifyTokenConstantTime(expectedToken: String, candidateToken: String?): Boolean {
        if (expectedToken.isEmpty() || candidateToken.isNullOrEmpty()) return false
        val expectedBytes = expectedToken.toByteArray(Charsets.UTF_8)
        val candidateBytes = candidateToken.toByteArray(Charsets.UTF_8)
        if (expectedBytes.size != candidateBytes.size) return false
        return MessageDigest.isEqual(expectedBytes, candidateBytes)
    }

    fun isValidTokenFormat(token: String?): Boolean {
        if (token == null || token.length != TOKEN_HEX_LENGTH) return false
        return token.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    fun encodeSimpleRequest(command: DirectIpcCommand, token: String): String {
        return """{"cmd":"${command.name}","token":"${escapeJson(token)}"}"""
    }

    fun encodeStartCaptureRequest(
        token: String,
        displayWidth: Int,
        displayHeight: Int,
        displayRotation: Int
    ): String {
        val w = displayWidth.coerceIn(240, 8192)
        val h = displayHeight.coerceIn(240, 8192)
        val rot = displayRotation.coerceIn(0, 3)
        return """{"cmd":"START_CAPTURE","token":"${escapeJson(token)}","w":$w,"h":$h,"rot":$rot}"""
    }

    fun encodeInjectRequest(
        token: String,
        batch: DispatchBatch,
        gestureId: String
    ): String {
        val sb = StringBuilder(512)
        sb.append("""{"cmd":"INJECT_GESTURE","token":"${escapeJson(token)}","gid":"${escapeJson(gestureId)}","strokes":[""")
        batch.strokes.forEachIndexed { idx, stroke ->
            if (idx > 0) sb.append(',')
            appendStrokeJson(sb, stroke)
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendStrokeJson(sb: StringBuilder, stroke: ScaledStroke) {
        sb.append("""{"f":${stroke.fingerId},"s":${stroke.relativeStartTimeMs.coerceAtLeast(0L)},"d":${stroke.durationMs.coerceAtLeast(1L)},"p":[""")
        stroke.points.forEachIndexed { pIdx, pt ->
            if (pIdx > 0) sb.append(',')
            sb.append('[')
            sb.append(formatCoord(pt.x))
            sb.append(',')
            sb.append(formatCoord(pt.y))
            sb.append(',')
            sb.append(pt.relativeTimeMs.coerceAtLeast(0L))
            sb.append(']')
        }
        sb.append("]}")
    }

    fun encodeTouchFrameEvent(frame: DirectTouchEventFrame): String {
        val sb = StringBuilder(160)
        sb.append("""{"type":"TOUCH_FRAME","a":${frame.actionMasked},"i":${frame.actionIndex},"t":${frame.eventTimeMs},"pts":[""")
        frame.pointers.forEachIndexed { idx, p ->
            if (idx > 0) sb.append(',')
            sb.append('[')
            sb.append(p.pointerId)
            sb.append(',')
            sb.append(formatCoord(p.x))
            sb.append(',')
            sb.append(formatCoord(p.y))
            sb.append(']')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun decodeTouchFrameEvent(line: String): DirectTouchEventFrame? {
        if (!line.contains("\"type\":\"TOUCH_FRAME\"")) return null
        val action = extractInt(line, "a") ?: return null
        val index = extractInt(line, "i") ?: return null
        val time = extractLong(line, "t") ?: return null
        val ptsStart = line.indexOf("\"pts\":[")
        if (ptsStart < 0) return null
        val arrayStart = ptsStart + 7
        val arrayEnd = line.lastIndexOf("]}")
        if (arrayEnd <= arrayStart) return null
        val inner = line.substring(arrayStart, arrayEnd)
        val pointers = mutableListOf<DirectPointerPoint>()
        var cursor = 0
        while (cursor < inner.length) {
            val open = inner.indexOf('[', cursor)
            if (open < 0) break
            val close = inner.indexOf(']', open)
            if (close < 0) break
            val parts = inner.substring(open + 1, close).split(',')
            if (parts.size == 3) {
                val id = parts[0].trim().toIntOrNull()
                val x = parts[1].trim().toFloatOrNull()
                val y = parts[2].trim().toFloatOrNull()
                if (id != null && x != null && y != null && x.isFinite() && y.isFinite()) {
                    pointers.add(DirectPointerPoint(id, x, y))
                }
            }
            cursor = close + 1
        }
        if (pointers.isEmpty()) return null
        return DirectTouchEventFrame(
            actionMasked = action,
            actionIndex = index.coerceIn(0, pointers.lastIndex),
            pointers = pointers,
            eventTimeMs = time
        )
    }

    fun encodeOkResponse(
        message: String = "ok",
        extraFields: Map<String, String> = emptyMap()
    ): String {
        val sb = StringBuilder(256)
        sb.append("""{"status":"OK","msg":"${escapeJson(message)}"""")
        for ((k, v) in extraFields) {
            sb.append(",\"").append(escapeJson(k)).append("\":").append(v)
        }
        sb.append('}')
        return sb.toString()
    }

    fun encodeErrorResponse(code: String, reason: String): String {
        return """{"status":"ERROR","code":"${escapeJson(code)}","reason":"${escapeJson(reason)}"}"""
    }

    fun parseAndValidateRequest(rawLine: String): DirectParseResult {
        if (rawLine.length > MAX_FRAME_BYTES) {
            return DirectParseResult.Rejected("FRAME_TOO_LARGE", "IPC frame exceeds 64 KB safety bound.")
        }
        val trimmed = rawLine.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return DirectParseResult.Rejected("MALFORMED_JSON", "Request must be a JSON object.")
        }
        val cmdName = extractString(trimmed, "cmd")
        val cmd = DirectIpcCommand.parseOrNull(cmdName)
            ?: return DirectParseResult.Rejected(
                "DISALLOWED_COMMAND",
                "Command '${cmdName ?: ""}' is not in the Direct Helper allowlist."
            )
        val token = extractString(trimmed, "token")
            ?: return DirectParseResult.Rejected("MISSING_TOKEN", "Session token is required.")

        return when (cmd) {
            DirectIpcCommand.START_CAPTURE -> {
                val w = (extractInt(trimmed, "w") ?: 1080).coerceIn(240, 8192)
                val h = (extractInt(trimmed, "h") ?: 2400).coerceIn(240, 8192)
                val rot = (extractInt(trimmed, "rot") ?: 0).coerceIn(0, 3)
                DirectParseResult.Valid(
                    DirectIpcRequest(
                        command = cmd,
                        token = token,
                        displayWidth = w,
                        displayHeight = h,
                        displayRotation = rot
                    )
                )
            }
            DirectIpcCommand.INJECT_GESTURE -> {
                val gid = extractString(trimmed, "gid") ?: ""
                val strokes = parseStrokes(trimmed)
                    ?: return DirectParseResult.Rejected("INVALID_PAYLOAD", "Malformed or out-of-bounds gesture payload.")
                if (strokes.isEmpty() || strokes.size > MAX_SIMULTANEOUS_POINTERS) {
                    return DirectParseResult.Rejected(
                        "INVALID_STROKE_COUNT",
                        "Stroke count must be between 1 and $MAX_SIMULTANEOUS_POINTERS."
                    )
                }
                for (s in strokes) {
                    if (s.durationMs <= 0L || s.durationMs > MAX_GESTURE_DURATION_MS) {
                        return DirectParseResult.Rejected("INVALID_DURATION", "Stroke duration out of bounds.")
                    }
                    if (s.points.isEmpty() || s.points.size > MAX_STROKE_POINTS) {
                        return DirectParseResult.Rejected("INVALID_POINTS", "Stroke point count out of bounds.")
                    }
                    if (s.points.any { !it.x.isFinite() || !it.y.isFinite() || it.x < 0f || it.y < 0f || it.x > 16384f || it.y > 16384f }) {
                        return DirectParseResult.Rejected("INVALID_COORDS", "Touch coordinate out of safe bounds.")
                    }
                }
                DirectParseResult.Valid(
                    DirectIpcRequest(
                        command = cmd,
                        token = token,
                        injectPayload = DirectInjectPayload(gestureId = gid, strokes = strokes)
                    )
                )
            }
            else -> DirectParseResult.Valid(DirectIpcRequest(command = cmd, token = token))
        }
    }

    private fun parseStrokes(json: String): List<DirectInjectStroke>? {
        val startMarker = "\"strokes\":["
        val idx = json.indexOf(startMarker)
        if (idx < 0) return null
        val contentStart = idx + startMarker.length
        val contentEnd = json.lastIndexOf(']')
        if (contentEnd < contentStart) return null
        val arrayBody = json.substring(contentStart, contentEnd).trim()
        if (arrayBody.isEmpty()) return emptyList()

        val result = mutableListOf<DirectInjectStroke>()
        var cursor = 0
        while (cursor < arrayBody.length) {
            val objStart = arrayBody.indexOf('{', cursor)
            if (objStart < 0) break
            var depth = 0
            var objEnd = -1
            for (i in objStart until arrayBody.length) {
                when (arrayBody[i]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            objEnd = i
                            break
                        }
                    }
                }
            }
            if (objEnd < 0) return null
            val obj = arrayBody.substring(objStart, objEnd + 1)
            val fingerId = extractInt(obj, "f") ?: return null
            val startMs = extractLong(obj, "s") ?: return null
            val durMs = extractLong(obj, "d") ?: return null
            val ptsMarker = "\"p\":["
            val ptsIdx = obj.indexOf(ptsMarker)
            if (ptsIdx < 0) return null
            val ptsEnd = obj.lastIndexOf(']')
            if (ptsEnd <= ptsIdx + ptsMarker.length) return null
            val ptsBody = obj.substring(ptsIdx + ptsMarker.length, ptsEnd)
            val points = mutableListOf<DirectInjectPoint>()
            var pCursor = 0
            while (pCursor < ptsBody.length) {
                val pOpen = ptsBody.indexOf('[', pCursor)
                if (pOpen < 0) break
                val pClose = ptsBody.indexOf(']', pOpen)
                if (pClose < 0) return null
                val parts = ptsBody.substring(pOpen + 1, pClose).split(',')
                if (parts.size != 3) return null
                val x = parts[0].trim().toFloatOrNull() ?: return null
                val y = parts[1].trim().toFloatOrNull() ?: return null
                val relT = parts[2].trim().toLongOrNull() ?: return null
                points.add(DirectInjectPoint(x = x, y = y, relativeTimeMs = relT.coerceAtLeast(0L)))
                pCursor = pClose + 1
            }
            result.add(
                DirectInjectStroke(
                    fingerId = fingerId.coerceIn(0, MAX_SIMULTANEOUS_POINTERS - 1),
                    relativeStartTimeMs = startMs.coerceAtLeast(0L),
                    durationMs = durMs,
                    points = points
                )
            )
            cursor = objEnd + 1
        }
        return result
    }

    fun extractString(json: String, key: String): String? {
        val pattern = "\"$key\":\""
        val start = json.indexOf(pattern)
        if (start < 0) return null
        val valStart = start + pattern.length
        val sb = StringBuilder()
        var i = valStart
        while (i < json.length) {
            val c = json[i]
            if (c == '\\' && i + 1 < json.length) {
                val next = json[i + 1]
                when (next) {
                    '"', '\\', '/' -> sb.append(next)
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(next)
                }
                i += 2
            } else if (c == '"') {
                return sb.toString()
            } else {
                sb.append(c)
                i++
            }
        }
        return null
    }

    fun extractInt(json: String, key: String): Int? = extractLong(json, key)?.toInt()

    fun extractLong(json: String, key: String): Long? {
        val pattern = "\"$key\":"
        val start = json.indexOf(pattern)
        if (start < 0) return null
        var i = start + pattern.length
        while (i < json.length && json[i] == ' ') i++
        val numStart = i
        if (i < json.length && json[i] == '-') i++
        while (i < json.length && json[i] in '0'..'9') i++
        if (i == numStart) return null
        return json.substring(numStart, i).toLongOrNull()
    }

    fun extractBoolean(json: String, key: String): Boolean? {
        val pattern = "\"$key\":"
        val start = json.indexOf(pattern)
        if (start < 0) return null
        val tail = json.substring(start + pattern.length).trimStart()
        return when {
            tail.startsWith("true") -> true
            tail.startsWith("false") -> false
            else -> null
        }
    }

    fun escapeJson(raw: String): String {
        val sb = StringBuilder(raw.length + 8)
        for (c in raw) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code >= 0x20) sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun formatCoord(v: Float): String {
        if (!v.isFinite()) return "0"
        val rounded = (v * 10f).toInt() / 10f
        return rounded.toString()
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )
}
