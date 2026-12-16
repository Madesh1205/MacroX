package com.example.direct.protocol

import com.example.direct.DirectPointerPoint
import com.example.direct.DirectTouchEventFrame
import com.example.playback.DispatchBatch
import com.example.playback.ScaledStroke
import java.io.ByteArrayOutputStream
import java.io.InputStream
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
    UPDATE_DISPLAY,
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
    val injectPayload: DirectInjectPayload? = null,
    val cancelGestureId: String? = null
)

data class DirectIpcResponse(
    val status: String,
    val message: String? = null,
    val code: String? = null,
    val reason: String? = null,
    val fields: Map<String, Any?> = emptyMap()
) {
    val isOk: Boolean get() = status == "OK"
    val isError: Boolean get() = status == "ERROR"

    fun stringField(key: String): String? = fields[key] as? String
    fun intField(key: String): Int? = (fields[key] as? Number)?.toInt()
    fun longField(key: String): Long? = (fields[key] as? Number)?.toLong()
    fun booleanField(key: String): Boolean? = fields[key] as? Boolean
}

sealed class DirectParseResult {
    data class Valid(val request: DirectIpcRequest) : DirectParseResult()
    data class Rejected(val code: String, val reason: String) : DirectParseResult()
}

sealed class BoundedLineResult {
    data class Line(val text: String) : BoundedLineResult()
    data object Eof : BoundedLineResult()
    data object TooLarge : BoundedLineResult()
}

/**
 * Spec-compliant, zero-dependency recursive-descent JSON parser hardened against
 * excessive nesting (`StackOverflowError`), oversized inputs, huge strings, and
 * collection/node amplification attacks.
 *
 * Works identically on pure JVM tests and inside Android `app_process` without
 * relying on Android framework `org.json` stubs or fragile substring matching.
 */
internal class StrictJsonParser(
    private val src: String,
    private val maxChars: Int = DirectIpcProtocol.MAX_FRAME_BYTES,
    private val maxDepth: Int = MAX_JSON_DEPTH,
    private val maxCollectionElements: Int = MAX_COLLECTION_ELEMENTS,
    private val maxTotalValues: Int = MAX_TOTAL_VALUES,
    private val maxStringLength: Int = MAX_STRING_LENGTH
) {
    private var pos = 0
    private var depth = 0
    private var totalValues = 0

    fun parseObject(): Map<String, Any?>? {
        if (src.length > maxChars) return null
        skipWs()
        if (pos >= src.length || src[pos] != '{') return null
        val obj = readObject() ?: return null
        skipWs()
        return if (pos == src.length) obj else null
    }

    private fun readValue(): Any? {
        if (++totalValues > maxTotalValues) return INVALID
        skipWs()
        if (pos >= src.length) return INVALID
        return when (src[pos]) {
            '{' -> readObject() ?: INVALID
            '[' -> readArray() ?: INVALID
            '"' -> readString() ?: INVALID
            't' -> if (src.startsWith("true", pos)) { pos += 4; true } else INVALID
            'f' -> if (src.startsWith("false", pos)) { pos += 5; false } else INVALID
            'n' -> if (src.startsWith("null", pos)) { pos += 4; null } else INVALID
            '-', in '0'..'9' -> readNumber() ?: INVALID
            else -> INVALID
        }
    }

    private fun readObject(): Map<String, Any?>? {
        if (pos >= src.length || src[pos] != '{') return null
        if (depth >= maxDepth) return null
        depth++
        try {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            var count = 0
            while (pos < src.length) {
                if (++count > maxCollectionElements) return null
                skipWs()
                if (pos >= src.length || src[pos] != '"') return null
                val key = readString() ?: return null
                skipWs()
                if (pos >= src.length || src[pos] != ':') return null
                pos++ // ':'
                val value = readValue()
                if (value === INVALID) return null
                map[key] = value
                skipWs()
                if (pos >= src.length) return null
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return null
                }
            }
            return null
        } finally {
            depth--
        }
    }

    private fun readArray(): List<Any?>? {
        if (pos >= src.length || src[pos] != '[') return null
        if (depth >= maxDepth) return null
        depth++
        try {
            pos++ // '['
            skipWs()
            val list = ArrayList<Any?>()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            var count = 0
            while (pos < src.length) {
                if (++count > maxCollectionElements) return null
                val value = readValue()
                if (value === INVALID) return null
                list.add(value)
                skipWs()
                if (pos >= src.length) return null
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> return null
                }
            }
            return null
        } finally {
            depth--
        }
    }

    private fun readString(): String? {
        if (pos >= src.length || src[pos] != '"') return null
        pos++ // '"'
        val sb = StringBuilder()
        while (pos < src.length) {
            val c = src[pos++]
            when {
                c == '"' -> return sb.toString()
                c == '\\' -> {
                    if (pos >= src.length) return null
                    if (sb.length >= maxStringLength) return null
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > src.length) return null
                            val hex = src.substring(pos, pos + 4)
                            val code = hex.toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            pos += 4
                        }
                        else -> return null
                    }
                }
                c.code < 0x20 -> return null
                else -> {
                    if (sb.length >= maxStringLength) return null
                    sb.append(c)
                }
            }
        }
        return null
    }

    private fun readNumber(): Number? {
        val start = pos
        if (pos < src.length && src[pos] == '-') pos++
        if (pos >= src.length || src[pos] !in '0'..'9') return null
        while (pos < src.length && src[pos] in '0'..'9') {
            pos++
            if (pos - start > MAX_NUMBER_CHARS) return null
        }
        var isFloat = false
        if (pos < src.length && src[pos] == '.') {
            isFloat = true
            pos++
            if (pos >= src.length || src[pos] !in '0'..'9') return null
            while (pos < src.length && src[pos] in '0'..'9') {
                pos++
                if (pos - start > MAX_NUMBER_CHARS) return null
            }
        }
        if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
            isFloat = true
            pos++
            if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
            if (pos >= src.length || src[pos] !in '0'..'9') return null
            while (pos < src.length && src[pos] in '0'..'9') {
                pos++
                if (pos - start > MAX_NUMBER_CHARS) return null
            }
        }
        val token = src.substring(start, pos)
        return if (isFloat) {
            token.toDoubleOrNull()?.takeIf { it.isFinite() }
        } else {
            token.toLongOrNull() ?: token.toDoubleOrNull()?.takeIf { it.isFinite() }
        }
    }

    private fun skipWs() {
        while (pos < src.length && (src[pos] == ' ' || src[pos] == '\t' || src[pos] == '\r' || src[pos] == '\n')) {
            pos++
        }
    }

    internal companion object {
        const val MAX_JSON_DEPTH = 16
        const val MAX_COLLECTION_ELEMENTS = 1_024
        const val MAX_TOTAL_VALUES = 12_000
        const val MAX_STRING_LENGTH = 8_192
        const val MAX_NUMBER_CHARS = 64
        val INVALID = Any()
    }
}

/**
 * Lightweight, structured JSON-line protocol codec and validator shared by
 * DirectHelperMain (running via app_process), ShizukuDirectUserService,
 * and DirectEngineClient (running inside MacroX).
 */
object DirectIpcProtocol {
    const val PROTOCOL_VERSION = 1
    const val MAX_FRAME_BYTES = 65_536
    const val MAX_SIMULTANEOUS_POINTERS = 10
    const val MAX_BATCH_STROKES = 64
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

    fun encodeCancelInjectionRequest(token: String, gestureId: String? = null): String {
        val gid = gestureId?.trim().orEmpty()
        return if (gid.isEmpty()) {
            encodeSimpleRequest(DirectIpcCommand.CANCEL_INJECTION, token)
        } else {
            """{"cmd":"CANCEL_INJECTION","token":"${escapeJson(token)}","gid":"${escapeJson(gid)}"}"""
        }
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

    fun encodeUpdateDisplayRequest(
        token: String,
        displayWidth: Int,
        displayHeight: Int,
        displayRotation: Int
    ): String {
        val w = displayWidth.coerceIn(240, 8192)
        val h = displayHeight.coerceIn(240, 8192)
        val rot = displayRotation.coerceIn(0, 3)
        return """{"cmd":"UPDATE_DISPLAY","token":"${escapeJson(token)}","w":$w,"h":$h,"rot":$rot}"""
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

    /**
     * Reads a single `\n`-delimited UTF-8 line from [input] without ever allocating more than
     * [maxBytes] bytes in memory (prevents OOM from unauthenticated peers streaming unbounded
     * payloads without a newline).
     */
    fun readBoundedLine(input: InputStream, maxBytes: Int = MAX_FRAME_BYTES): BoundedLineResult {
        val out = ByteArrayOutputStream(256)
        var sawAnyByte = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (!sawAnyByte) {
                    BoundedLineResult.Eof
                } else {
                    BoundedLineResult.Line(String(out.toByteArray(), Charsets.UTF_8).trimEnd('\r'))
                }
            }
            sawAnyByte = true
            if (b == '\n'.code) {
                return BoundedLineResult.Line(String(out.toByteArray(), Charsets.UTF_8).trimEnd('\r'))
            }
            if (out.size() >= maxBytes) {
                return BoundedLineResult.TooLarge
            }
            out.write(b)
        }
    }

    fun decodeTouchFrameEvent(line: String): DirectTouchEventFrame? {
        if (line.length > MAX_FRAME_BYTES || line.toByteArray(Charsets.UTF_8).size > MAX_FRAME_BYTES) return null
        val obj = StrictJsonParser(line).parseObject() ?: return null
        if (obj["type"] as? String != "TOUCH_FRAME") return null
        val action = (obj["a"] as? Number)?.toInt() ?: return null
        val index = (obj["i"] as? Number)?.toInt() ?: return null
        val time = (obj["t"] as? Number)?.toLong() ?: return null
        val ptsRaw = obj["pts"] as? List<*> ?: return null
        val pointers = ArrayList<DirectPointerPoint>(ptsRaw.size)
        for (entry in ptsRaw) {
            val tuple = entry as? List<*> ?: continue
            if (tuple.size != 3) continue
            val id = (tuple[0] as? Number)?.toInt() ?: continue
            val x = (tuple[1] as? Number)?.toFloat() ?: continue
            val y = (tuple[2] as? Number)?.toFloat() ?: continue
            if (x.isFinite() && y.isFinite()) {
                pointers.add(DirectPointerPoint(id, x, y))
            }
        }
        if (pointers.isEmpty()) return null
        return DirectTouchEventFrame(
            actionMasked = action,
            actionIndex = index.coerceIn(0, pointers.lastIndex),
            pointers = pointers,
            eventTimeMs = time
        )
    }

    fun parseResponse(rawLine: String?): DirectIpcResponse? {
        if (rawLine.isNullOrBlank() || rawLine.length > MAX_FRAME_BYTES || rawLine.toByteArray(Charsets.UTF_8).size > MAX_FRAME_BYTES) return null
        val obj = StrictJsonParser(rawLine).parseObject() ?: return null
        val status = obj["status"] as? String ?: return null
        return DirectIpcResponse(
            status = status,
            message = obj["msg"] as? String,
            code = obj["code"] as? String,
            reason = obj["reason"] as? String,
            fields = obj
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
        if (rawLine.length > MAX_FRAME_BYTES || rawLine.toByteArray(Charsets.UTF_8).size > MAX_FRAME_BYTES) {
            return DirectParseResult.Rejected("FRAME_TOO_LARGE", "IPC frame exceeds 64 KB safety bound.")
        }
        val obj = StrictJsonParser(rawLine).parseObject()
            ?: return DirectParseResult.Rejected("MALFORMED_JSON", "Request must be a valid JSON object.")

        val cmdName = obj["cmd"] as? String
        val cmd = DirectIpcCommand.parseOrNull(cmdName)
            ?: return DirectParseResult.Rejected(
                "DISALLOWED_COMMAND",
                "Command '${cmdName ?: ""}' is not in the Direct Helper allowlist."
            )
        val token = obj["token"] as? String
            ?: return DirectParseResult.Rejected("MISSING_TOKEN", "Session token is required.")

        return when (cmd) {
            DirectIpcCommand.START_CAPTURE,
            DirectIpcCommand.UPDATE_DISPLAY -> {
                val w = ((obj["w"] as? Number)?.toInt() ?: 1080).coerceIn(240, 8192)
                val h = ((obj["h"] as? Number)?.toInt() ?: 2400).coerceIn(240, 8192)
                val rot = ((obj["rot"] as? Number)?.toInt() ?: 0).coerceIn(0, 3)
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
                val gid = (obj["gid"] as? String).orEmpty()
                val strokes = parseStrokes(obj["strokes"])
                    ?: return DirectParseResult.Rejected("INVALID_PAYLOAD", "Malformed or out-of-bounds gesture payload.")
                validateInjectStrokes(strokes)?.let { rejected -> return rejected }
                DirectParseResult.Valid(
                    DirectIpcRequest(
                        command = cmd,
                        token = token,
                        injectPayload = DirectInjectPayload(gestureId = gid, strokes = strokes)
                    )
                )
            }
            DirectIpcCommand.CANCEL_INJECTION -> {
                val gid = (obj["gid"] as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 }
                DirectParseResult.Valid(
                    DirectIpcRequest(
                        command = cmd,
                        token = token,
                        cancelGestureId = gid
                    )
                )
            }
            else -> DirectParseResult.Valid(DirectIpcRequest(command = cmd, token = token))
        }
    }

    /**
     * Strictly validates a gesture batch's pointer IDs, coordinates, monotonic point timestamps,
     * same-finger non-overlapping lifetimes, and peak simultaneous pointer concurrency.
     *
     * Valid simultaneous multitouch across distinct `fingerId`s (up to [MAX_SIMULTANEOUS_POINTERS])
     * and valid sequential reuse of the same `fingerId` (`nextStart >= prevEnd`) are preserved.
     * Returns `null` when valid, or a [DirectParseResult.Rejected] describing the exact defect.
     */
    fun validateInjectStrokes(strokes: List<DirectInjectStroke>): DirectParseResult.Rejected? {
        if (strokes.isEmpty() || strokes.size > MAX_BATCH_STROKES) {
            return DirectParseResult.Rejected(
                "INVALID_STROKE_COUNT",
                "Stroke count must be between 1 and $MAX_BATCH_STROKES."
            )
        }
        val strokesByFinger = HashMap<Int, MutableList<DirectInjectStroke>>()
        for (s in strokes) {
            if (s.fingerId !in 0 until MAX_SIMULTANEOUS_POINTERS) {
                return DirectParseResult.Rejected(
                    "INVALID_FINGER_ID",
                    "Finger ID ${s.fingerId} is out of valid range 0..${MAX_SIMULTANEOUS_POINTERS - 1}."
                )
            }
            if (s.relativeStartTimeMs < 0L || s.relativeStartTimeMs > MAX_GESTURE_DURATION_MS) {
                return DirectParseResult.Rejected(
                    "INVALID_TIMING",
                    "Stroke start offset ${s.relativeStartTimeMs}ms is out of bounds."
                )
            }
            if (s.durationMs <= 0L || s.durationMs > MAX_GESTURE_DURATION_MS) {
                return DirectParseResult.Rejected("INVALID_DURATION", "Stroke duration out of bounds.")
            }
            if (s.relativeStartTimeMs > Long.MAX_VALUE - s.durationMs) {
                return DirectParseResult.Rejected("INVALID_TIMING", "Stroke timing overflow.")
            }
            if (s.points.isEmpty() || s.points.size > MAX_STROKE_POINTS) {
                return DirectParseResult.Rejected("INVALID_POINTS", "Stroke point count out of bounds.")
            }
            var prevPointTimeMs = -1L
            for (pt in s.points) {
                if (!pt.x.isFinite() || !pt.y.isFinite() || pt.x < 0f || pt.y < 0f || pt.x > 16384f || pt.y > 16384f) {
                    return DirectParseResult.Rejected("INVALID_COORDS", "Touch coordinate out of safe bounds.")
                }
                if (pt.relativeTimeMs < 0L || pt.relativeTimeMs > MAX_GESTURE_DURATION_MS) {
                    return DirectParseResult.Rejected("INVALID_TIMING", "Point relative timestamp out of bounds.")
                }
                if (pt.relativeTimeMs < prevPointTimeMs) {
                    return DirectParseResult.Rejected(
                        "INVALID_TIMING",
                        "Stroke point timestamps must be monotonically non-decreasing."
                    )
                }
                prevPointTimeMs = pt.relativeTimeMs
            }
            strokesByFinger.getOrPut(s.fingerId) { mutableListOf() }.add(s)
        }

        // Reject overlapping strokes that reuse the same fingerId while it is already active.
        for ((fingerId, fingerStrokes) in strokesByFinger) {
            if (fingerStrokes.size <= 1) continue
            fingerStrokes.sortWith(
                compareBy<DirectInjectStroke> { it.relativeStartTimeMs }.thenBy { it.durationMs }
            )
            for (i in 1 until fingerStrokes.size) {
                val prev = fingerStrokes[i - 1]
                val next = fingerStrokes[i]
                val prevEndMs = prev.relativeStartTimeMs + prev.durationMs
                if (next.relativeStartTimeMs < prevEndMs) {
                    return DirectParseResult.Rejected(
                        "OVERLAPPING_FINGER_STROKE",
                        "Overlapping strokes for fingerId=$fingerId (previous ends at ${prevEndMs}ms, next starts at ${next.relativeStartTimeMs}ms)."
                    )
                }
            }
        }

        if (computePeakSimultaneousPointers(strokes) > MAX_SIMULTANEOUS_POINTERS) {
            return DirectParseResult.Rejected(
                "INVALID_STROKE_COUNT",
                "Simultaneous pointer count exceeds maximum of $MAX_SIMULTANEOUS_POINTERS."
            )
        }
        return null
    }

    private fun computePeakSimultaneousPointers(strokes: List<DirectInjectStroke>): Int {
        if (strokes.isEmpty()) return 0
        val events = ArrayList<Pair<Long, Int>>(strokes.size * 2)
        for (s in strokes) {
            val start = s.relativeStartTimeMs.coerceAtLeast(0L)
            val end = start + s.durationMs.coerceAtLeast(1L)
            events.add(start to +1)
            events.add(end to -1)
        }
        events.sortWith(compareBy<Pair<Long, Int>> { it.first }.thenBy { it.second })
        var current = 0
        var peak = 0
        for ((_, delta) in events) {
            current += delta
            if (current > peak) peak = current
        }
        return peak
    }

    private fun parseStrokes(raw: Any?): List<DirectInjectStroke>? {
        val list = raw as? List<*> ?: return null
        val result = ArrayList<DirectInjectStroke>(list.size)
        for (entry in list) {
            val map = entry as? Map<*, *> ?: return null
            val fingerId = (map["f"] as? Number)?.toInt() ?: return null
            val startMs = (map["s"] as? Number)?.toLong() ?: return null
            val durMs = (map["d"] as? Number)?.toLong() ?: return null
            val ptsRaw = map["p"] as? List<*> ?: return null
            val points = ArrayList<DirectInjectPoint>(ptsRaw.size)
            for (ptEntry in ptsRaw) {
                val tuple = ptEntry as? List<*> ?: return null
                if (tuple.size != 3) return null
                val x = (tuple[0] as? Number)?.toFloat() ?: return null
                val y = (tuple[1] as? Number)?.toFloat() ?: return null
                val relT = (tuple[2] as? Number)?.toLong() ?: return null
                points.add(DirectInjectPoint(x = x, y = y, relativeTimeMs = relT))
            }
            result.add(
                DirectInjectStroke(
                    fingerId = fingerId,
                    relativeStartTimeMs = startMs,
                    durationMs = durMs,
                    points = points
                )
            )
        }
        return result
    }

    fun extractString(json: String, key: String): String? {
        return StrictJsonParser(json).parseObject()?.get(key) as? String
    }

    fun extractInt(json: String, key: String): Int? {
        return (StrictJsonParser(json).parseObject()?.get(key) as? Number)?.toInt()
    }

    fun extractLong(json: String, key: String): Long? {
        return (StrictJsonParser(json).parseObject()?.get(key) as? Number)?.toLong()
    }

    fun extractBoolean(json: String, key: String): Boolean? {
        return StrictJsonParser(json).parseObject()?.get(key) as? Boolean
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
