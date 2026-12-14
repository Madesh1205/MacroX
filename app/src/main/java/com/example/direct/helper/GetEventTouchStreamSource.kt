package com.example.direct.helper

import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.capture.TouchscreenDeviceProber
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class TouchProbeResult(
    val calibration: TouchAxisCalibration?,
    val diagnostic: String,
    val allCalibrations: List<TouchAxisCalibration> = listOfNotNull(calibration)
)

/**
 * Pure-Kotlin little-endian Linux `struct input_event` decoder.
 *
 * Linux kernel layout:
 * - 64-bit ABI (arm64-v8a, x86_64): 24 bytes -> int64 tv_sec, int64 tv_usec, uint16 type, uint16 code, int32 value
 * - 32-bit ABI (armeabi-v7a, x86):  16 bytes -> uint32 tv_sec, uint32 tv_usec, uint16 type, uint16 code, int32 value
 *
 * Reading `/dev/input/eventX` directly via `FileInputStream` avoids Bionic libc's 4KB–8KB stdout
 * pipe full-buffering on `getevent -lt`, ensuring every single tap/swipe arrives immediately with
 * zero buffering delay and without calling EVIOCGRAB.
 */
object EvdevBinaryDecoder {
    const val EVENT_SIZE_64_BIT = 24
    const val EVENT_SIZE_32_BIT = 16

    fun detectIs64Bit(): Boolean {
        val android64 = runCatching {
            val procClass = Class.forName("android.os.Process")
            val is64 = procClass.getMethod("is64Bit").invoke(null) as? Boolean
            is64
        }.getOrNull()
        if (android64 != null) return android64

        val arch = System.getProperty("os.arch").orEmpty().lowercase()
        val dataModel = System.getProperty("sun.arch.data.model").orEmpty()
        return dataModel == "64" || arch.contains("64")
    }

    fun eventSizeBytes(is64Bit: Boolean): Int =
        if (is64Bit) EVENT_SIZE_64_BIT else EVENT_SIZE_32_BIT

    fun decodePackets(
        buffer: ByteArray,
        bytesRead: Int,
        is64Bit: Boolean,
        onEvent: (type: Int, code: Int, value: Int, eventTimeMs: Long) -> Unit
    ): Int {
        val structSize = eventSizeBytes(is64Bit)
        if (bytesRead < structSize) return 0
        val bb = ByteBuffer.wrap(buffer, 0, bytesRead).order(ByteOrder.LITTLE_ENDIAN)
        val count = bytesRead / structSize
        for (i in 0 until count) {
            val offset = i * structSize
            val sec: Long
            val usec: Long
            val type: Int
            val code: Int
            val value: Int
            if (is64Bit) {
                sec = bb.getLong(offset)
                usec = bb.getLong(offset + 8)
                type = bb.getShort(offset + 16).toInt() and 0xFFFF
                code = bb.getShort(offset + 18).toInt() and 0xFFFF
                value = bb.getInt(offset + 20)
            } else {
                sec = bb.getInt(offset).toLong() and 0xFFFFFFFFL
                usec = bb.getInt(offset + 4).toLong() and 0xFFFFFFFFL
                type = bb.getShort(offset + 8).toInt() and 0xFFFF
                code = bb.getShort(offset + 10).toInt() and 0xFFFF
                value = bb.getInt(offset + 12)
            }
            val timeMs = sec * 1000L + (usec / 1000L)
            onEvent(type, code, value, timeMs)
        }
        return count
    }
}

/**
 * Shared passive Linux touchscreen reader used by both [DirectHelperMain]
 * and [com.example.direct.activation.ShizukuDirectUserService].
 *
 * Guarantees (H2, H3, M6):
 * - Never calls EVIOCGRAB (physical touches continue to reach foreground games normally).
 * - Prefers direct unbuffered binary `FileInputStream("/dev/input/eventX")` reads so taps and
 *   short swipes are delivered immediately without Bionic `getevent` stdout pipe buffering.
 * - Opens each detected candidate touchscreen device independently so unrelated non-touch
 *   `/dev/input/event*` permission denials never affect capture.
 * - Falls back cleanly to `getevent -lt` when direct device open is unavailable or when a custom
 *   `processStarter` is injected in unit tests.
 * - Captures `getevent -pl` exit codes and SELinux/permission stderr diagnostics.
 * - Detects unexpected EOF/process death and notifies [onError] so MacroX responds immediately.
 * - Reaps child processes and closes open file streams cleanly on `stopReading()`.
 */
class GetEventTouchStreamSource(
    initialProbe: TouchProbeResult,
    private val probeFn: () -> TouchProbeResult = { probeTouchscreenDevice() },
    private val processStarter: ((String) -> java.lang.Process)? = null,
    private val startupVerifyMs: Long = DEFAULT_STARTUP_VERIFY_MS,
    private val binaryStreamOpener: ((String) -> InputStream)? = null,
    private val is64BitArch: Boolean = EvdevBinaryDecoder.detectIs64Bit()
) : RawTouchStreamSource {

    private val calibrationRef = AtomicReference<TouchAxisCalibration?>(initialProbe.calibration)
    private val allCalibrationsRef = AtomicReference<List<TouchAxisCalibration>>(
        initialProbe.allCalibrations.ifEmpty { listOfNotNull(initialProbe.calibration) }
    )
    private val diagnosticRef = AtomicReference<String>(initialProbe.diagnostic)
    private val processRef = AtomicReference<java.lang.Process?>(null)
    private val readerThreads = CopyOnWriteArrayList<Thread>()
    private val openBinaryStreams = CopyOnWriteArrayList<InputStream>()
    private val active = AtomicBoolean(false)

    override val calibration: TouchAxisCalibration?
        get() = calibrationRef.get()

    override val allCalibrations: List<TouchAxisCalibration>
        get() = allCalibrationsRef.get().ifEmpty { listOfNotNull(calibrationRef.get()) }

    override val lastDiagnostic: String
        get() = diagnosticRef.get()

    override fun reprobeCalibration(): TouchAxisCalibration? {
        val result = runCatching { probeFn() }.getOrElse {
            TouchProbeResult(null, "Touchscreen probe failed: ${it.message ?: it.javaClass.simpleName}")
        }
        calibrationRef.set(result.calibration)
        allCalibrationsRef.set(result.allCalibrations.ifEmpty { listOfNotNull(result.calibration) })
        diagnosticRef.set(result.diagnostic)
        return result.calibration
    }

    override fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean {
        return startReadingEvents(
            onBinaryEvent = { devicePath, type, code, value, eventTimeMs ->
                // Convert binary event into canonical getevent line when caller only uses startReading(onLine)
                val sec = eventTimeMs / 1000L
                val usec = (eventTimeMs % 1000L) * 1000L
                val line = String.format(
                    java.util.Locale.US,
                    "[%8d.%06d] %s: %04x %04x %08x",
                    sec,
                    usec,
                    devicePath,
                    type and 0xFFFF,
                    code and 0xFFFF,
                    value
                )
                onLine(line)
            },
            onLine = onLine,
            onError = onError
        )
    }

    override fun startReadingEvents(
        onBinaryEvent: (devicePath: String, type: Int, code: Int, value: Int, eventTimeMs: Long) -> Unit,
        onLine: (String) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        var validCals = allCalibrations.filter { it.isValid }
        if (validCals.isEmpty()) {
            reprobeCalibration()
            validCals = allCalibrations.filter { it.isValid }
        }
        if (validCals.isEmpty()) {
            val diag = diagnosticRef.get().ifBlank { "No readable touchscreen /dev/input/eventX found." }
            onError(diag)
            return false
        }

        // If a unit test explicitly injected a processStarter without a binaryStreamOpener,
        // exercise the getevent -lt subprocess path directly.
        if (processStarter != null && binaryStreamOpener == null) {
            return startGetEventSubprocess(validCals, processStarter, onLine, onError)
        }

        // Production (and binary-reader tests): open /dev/input/eventX directly for zero-buffering capture!
        val opener = binaryStreamOpener ?: { devPath -> FileInputStream(File(devPath)) }
        val binaryResult = tryStartDirectBinaryReaders(validCals, opener, onBinaryEvent, onError)
        if (binaryResult.started) {
            return true
        }

        // Fallback to getevent -lt only if direct binary open failed (for example unusual permission setup)
        val fallbackStarter = processStarter ?: ::defaultGetEventStarter
        val fallbackOk = startGetEventSubprocess(validCals, fallbackStarter, onLine, onError)
        if (!fallbackOk && binaryResult.errorSummary.isNotBlank()) {
            diagnosticRef.set("${binaryResult.errorSummary}; fallback ${diagnosticRef.get()}")
        }
        return fallbackOk
    }

    private data class BinaryStartResult(
        val started: Boolean,
        val errorSummary: String = ""
    )

    private fun tryStartDirectBinaryReaders(
        validCals: List<TouchAxisCalibration>,
        opener: (String) -> InputStream,
        onBinaryEvent: (devicePath: String, type: Int, code: Int, value: Int, eventTimeMs: Long) -> Unit,
        onError: (String) -> Unit
    ): BinaryStartResult {
        stopReading()
        val opened = mutableListOf<Pair<String, InputStream>>()
        val openErrors = mutableListOf<String>()
        for (cal in validCals) {
            try {
                val stream = opener(cal.devicePath)
                opened.add(cal.devicePath to stream)
            } catch (t: Throwable) {
                openErrors.add("${cal.devicePath}: ${t.message ?: t.javaClass.simpleName}")
            }
        }
        if (opened.isEmpty()) {
            val summary = "Direct evdev open failed (${openErrors.joinToString("; ")})"
            diagnosticRef.set(summary)
            return BinaryStartResult(started = false, errorSummary = summary)
        }

        active.set(true)
        val remainingOpen = AtomicInteger(opened.size)
        val targetPaths = opened.joinToString(", ") { it.first }
        val structSize = EvdevBinaryDecoder.eventSizeBytes(is64BitArch)
        val bufferCapacity = structSize * 32

        for ((devPath, stream) in opened) {
            openBinaryStreams.add(stream)
            val thread = Thread({
                val buf = ByteArray(bufferCapacity)
                var leftover = 0
                try {
                    while (active.get()) {
                        val readCount = stream.read(buf, leftover, buf.size - leftover)
                        if (readCount < 0) break
                        if (readCount == 0) continue
                        val total = leftover + readCount
                        val decodedCount = EvdevBinaryDecoder.decodePackets(
                            buffer = buf,
                            bytesRead = total,
                            is64Bit = is64BitArch
                        ) { type, code, value, timeMs ->
                            onBinaryEvent(devPath, type, code, value, timeMs)
                        }
                        val consumed = decodedCount * structSize
                        leftover = total - consumed
                        if (leftover > 0 && consumed > 0) {
                            System.arraycopy(buf, consumed, buf, 0, leftover)
                        }
                    }
                    if (active.get() && remainingOpen.decrementAndGet() <= 0) {
                        if (active.compareAndSet(true, false)) {
                            val msg = "Direct evdev stream on $targetPaths reached EOF unexpectedly."
                            diagnosticRef.set(msg)
                            onError(msg)
                        }
                    }
                } catch (t: Throwable) {
                    if (active.get() && remainingOpen.decrementAndGet() <= 0) {
                        if (active.compareAndSet(true, false)) {
                            val msg = "Direct evdev stream error on $devPath: ${t.message ?: t.javaClass.simpleName}"
                            diagnosticRef.set(msg)
                            onError(msg)
                        }
                    }
                } finally {
                    openBinaryStreams.remove(stream)
                    runCatching { stream.close() }
                }
            }, "macrox-evdev-${devPath.substringAfterLast('/')}").apply {
                isDaemon = true
                start()
            }
            readerThreads.add(thread)
        }

        val archTag = if (is64BitArch) "64-bit" else "32-bit"
        diagnosticRef.set("Direct unbuffered evdev streaming from $targetPaths ($archTag)")
        return BinaryStartResult(started = true)
    }

    private fun startGetEventSubprocess(
        validCals: List<TouchAxisCalibration>,
        starter: (String) -> java.lang.Process,
        onLine: (String) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        val multiDevice = validCals.size > 1
        val devPathArg = if (multiDevice) "" else validCals.first().devicePath
        val displayTarget = if (multiDevice) {
            validCals.joinToString(", ") { it.devicePath }
        } else {
            validCals.first().devicePath
        }
        val candidatePaths = validCals.map { it.devicePath }.toSet()

        stopReading()
        return try {
            val proc = starter(devPathArg)
            processRef.set(proc)
            active.set(true)

            val earlyFailureRef = AtomicReference<String?>(null)
            val earlyDoneLatch = CountDownLatch(1)

            val thread = Thread({
                var reportedError = false
                val failedCandidates = HashSet<String>()
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                        while (active.get()) {
                            val line = reader.readLine() ?: break
                            if (looksLikePermissionOrDeviceError(line)) {
                                val isFatal = if (!multiDevice) {
                                    true
                                } else {
                                    val failedNode = ERROR_DEVICE_PATH_REGEX.find(line)?.groupValues?.get(1)
                                    if (failedNode == null) {
                                        true
                                    } else if (failedNode in candidatePaths) {
                                        failedCandidates.add(failedNode)
                                        failedCandidates.size >= candidatePaths.size
                                    } else {
                                        // Unrelated non-touch /dev/input/event node denied -> keep streaming touch devices!
                                        false
                                    }
                                }
                                if (isFatal) {
                                    val msg = "Touch stream error on $displayTarget: ${line.trim()}"
                                    diagnosticRef.set(msg)
                                    earlyFailureRef.compareAndSet(null, msg)
                                    earlyDoneLatch.countDown()
                                    if (active.compareAndSet(true, false)) {
                                        reportedError = true
                                        onError(msg)
                                    }
                                    break
                                }
                                continue
                            }
                            onLine(line)
                        }
                    }
                    // Clean EOF while capture was still expected to be active -> report immediately!
                    if (active.compareAndSet(true, false) && !reportedError) {
                        val exitCode = runCatching {
                            if (proc.waitFor(100, TimeUnit.MILLISECONDS)) proc.exitValue() else -1
                        }.getOrDefault(-1)
                        val msg = earlyFailureRef.get()
                            ?: "getevent stream on $displayTarget ended unexpectedly (exit=$exitCode)."
                        diagnosticRef.set(msg)
                        earlyFailureRef.compareAndSet(null, msg)
                        earlyDoneLatch.countDown()
                        onError(msg)
                    }
                } catch (e: Throwable) {
                    if (active.compareAndSet(true, false) && !reportedError) {
                        val msg = "Touch stream interrupted on $displayTarget: ${e.message ?: e.javaClass.simpleName}"
                        diagnosticRef.set(msg)
                        earlyFailureRef.compareAndSet(null, msg)
                        earlyDoneLatch.countDown()
                        onError(msg)
                    }
                } finally {
                    earlyDoneLatch.countDown()
                    reapProcess(proc)
                    processRef.compareAndSet(proc, null)
                }
            }, "macrox-getevent-reader").apply {
                isDaemon = true
                start()
            }
            readerThreads.add(thread)

            // Wait briefly to catch immediate SELinux/permission/ENODEV crashes before reporting OK
            if (startupVerifyMs > 0L) {
                earlyDoneLatch.await(startupVerifyMs, TimeUnit.MILLISECONDS)
            }
            val earlyErr = earlyFailureRef.get()
            if (earlyErr != null || !active.get() || !proc.isAlive) {
                val diag = earlyErr ?: "getevent exited immediately on $displayTarget (check SELinux / UID 2000 input permissions)."
                diagnosticRef.set(diag)
                stopReading()
                false
            } else {
                diagnosticRef.set("Passive capture streaming from $displayTarget")
                true
            }
        } catch (e: Throwable) {
            val diag = "Failed to start getevent on $displayTarget: ${e.message ?: e.javaClass.simpleName}"
            diagnosticRef.set(diag)
            onError(diag)
            false
        }
    }

    override fun stopReading() {
        active.set(false)
        val streams = openBinaryStreams.toList()
        openBinaryStreams.clear()
        for (stream in streams) {
            runCatching { stream.close() }
        }
        processRef.getAndSet(null)?.let { reapProcess(it) }
        val threads = readerThreads.toList()
        readerThreads.clear()
        for (t in threads) {
            runCatching { t.interrupt() }
        }
    }

    private fun reapProcess(proc: java.lang.Process) {
        runCatching {
            if (proc.isAlive) {
                proc.destroy()
                if (!proc.waitFor(250, TimeUnit.MILLISECONDS) && proc.isAlive) {
                    proc.destroyForcibly()
                    proc.waitFor(250, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    companion object {
        private const val DEFAULT_STARTUP_VERIFY_MS = 120L
        private val ERROR_DEVICE_PATH_REGEX = Regex("""(/dev/input/event\d+)""")

        private fun resolveGetEventBinary(): String {
            return if (File("/system/bin/getevent").exists()) "/system/bin/getevent" else "getevent"
        }

        private fun defaultGetEventStarter(devPath: String): java.lang.Process {
            val bin = resolveGetEventBinary()
            val cmd = if (devPath.isBlank()) {
                listOf(bin, "-lt")
            } else {
                listOf(bin, "-lt", devPath)
            }
            return ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
        }

        internal fun looksLikePermissionOrDeviceError(line: String): Boolean {
            val lower = line.lowercase()
            return lower.contains("could not open") ||
                lower.contains("permission denied") ||
                lower.contains("avc: denied") ||
                lower.contains("no such file or directory") ||
                lower.contains("no such device") ||
                lower.contains("operation not permitted")
        }

        fun probeTouchscreenDevice(): TouchProbeResult {
            return try {
                val proc = ProcessBuilder(resolveGetEventBinary(), "-pl")
                    .redirectErrorStream(true)
                    .start()
                val outputRef = AtomicReference("")
                val readerThread = Thread({
                    val text = runCatching {
                        proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    }.getOrDefault("")
                    outputRef.set(text)
                }, "macrox-getevent-probe").apply {
                    isDaemon = true
                    start()
                }
                val exited = proc.waitFor(2_500, TimeUnit.MILLISECONDS)
                if (!exited) {
                    proc.destroyForcibly()
                    runCatching { readerThread.join(250) }
                    return TouchProbeResult(null, "getevent -pl timed out after 2.5s.")
                }
                runCatching { readerThread.join(500) }
                val output = outputRef.get()
                val exitCode = proc.exitValue()
                val allCals = TouchscreenDeviceProber.parseAllGetEventDevices(output)
                val primary = allCals.firstOrNull()
                if (primary != null && primary.isValid) {
                    val extraNote = if (allCals.size > 1) {
                        " (+${allCals.size - 1} more: ${allCals.drop(1).joinToString(", ") { it.devicePath }})"
                    } else {
                        ""
                    }
                    TouchProbeResult(
                        calibration = primary,
                        diagnostic = "Detected ${primary.devicePath}$extraNote (X:${primary.minX}..${primary.maxX}, Y:${primary.minY}..${primary.maxY})",
                        allCalibrations = allCals
                    )
                } else {
                    val errLine = output.lineSequence()
                        .firstOrNull { looksLikePermissionOrDeviceError(it) }
                        ?.trim()
                    val diag = when {
                        errLine != null -> "getevent -pl denied/failed (exit=$exitCode): $errLine"
                        output.isBlank() -> "getevent -pl returned empty output (exit=$exitCode; possible SELinux restriction)."
                        else -> "No touchscreen reporting ABS_MT_POSITION_X/Y or ABS_X/ABS_Y found in getevent -pl (exit=$exitCode)."
                    }
                    TouchProbeResult(null, diag)
                }
            } catch (t: Throwable) {
                TouchProbeResult(null, "getevent -pl invocation failed: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }
}
