package com.example.direct.helper

import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.capture.TouchscreenDeviceProber
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class TouchProbeResult(
    val calibration: TouchAxisCalibration?,
    val diagnostic: String
)

/**
 * Shared passive Linux `getevent -lt` touchscreen reader used by both [DirectHelperMain]
 * and [com.example.direct.activation.ShizukuDirectUserService].
 *
 * Guarantees (H2, H3, M6):
 * - Never calls EVIOCGRAB (physical touches continue to reach foreground games normally).
 * - Captures `getevent -pl` exit codes and SELinux/permission stderr diagnostics.
 * - Verifies `getevent -lt` survives startup instead of returning optimistic success.
 * - Detects unexpected EOF/process death and notifies [onError] so MacroX falls back immediately.
 * - Reaps child processes cleanly using `destroy()` followed by `destroyForcibly()` fallback.
 * - Supports dynamic re-probing if the touchscreen evdev node re-enumerates after sleep/hot-plug.
 */
class GetEventTouchStreamSource(
    initialProbe: TouchProbeResult,
    private val probeFn: () -> TouchProbeResult = { probeTouchscreenDevice() },
    private val processStarter: (String) -> java.lang.Process = { devPath ->
        ProcessBuilder("getevent", "-lt", devPath)
            .redirectErrorStream(true)
            .start()
    },
    private val startupVerifyMs: Long = DEFAULT_STARTUP_VERIFY_MS
) : RawTouchStreamSource {

    private val calibrationRef = AtomicReference<TouchAxisCalibration?>(initialProbe.calibration)
    private val diagnosticRef = AtomicReference<String>(initialProbe.diagnostic)
    private val processRef = AtomicReference<java.lang.Process?>(null)
    private val readerThreadRef = AtomicReference<Thread?>(null)
    private val active = AtomicBoolean(false)

    override val calibration: TouchAxisCalibration?
        get() = calibrationRef.get()

    override val lastDiagnostic: String
        get() = diagnosticRef.get()

    override fun reprobeCalibration(): TouchAxisCalibration? {
        val result = runCatching { probeFn() }.getOrElse {
            TouchProbeResult(null, "Touchscreen probe failed: ${it.message ?: it.javaClass.simpleName}")
        }
        calibrationRef.set(result.calibration)
        diagnosticRef.set(result.diagnostic)
        return result.calibration
    }

    override fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean {
        val devPath = calibrationRef.get()?.takeIf { it.isValid }?.devicePath
            ?: reprobeCalibration()?.takeIf { it.isValid }?.devicePath
            ?: run {
                val diag = diagnosticRef.get().ifBlank { "No readable touchscreen /dev/input/eventX found." }
                onError(diag)
                return false
            }

        stopReading()
        return try {
            val proc = processStarter(devPath)
            processRef.set(proc)
            active.set(true)

            val earlyFailureRef = AtomicReference<String?>(null)
            val earlyDoneLatch = CountDownLatch(1)

            val thread = Thread({
                var reportedError = false
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                        while (active.get()) {
                            val line = reader.readLine() ?: break
                            if (looksLikePermissionOrDeviceError(line)) {
                                val msg = "Touch stream error on $devPath: ${line.trim()}"
                                diagnosticRef.set(msg)
                                earlyFailureRef.compareAndSet(null, msg)
                                earlyDoneLatch.countDown()
                                if (active.compareAndSet(true, false)) {
                                    reportedError = true
                                    onError(msg)
                                }
                                break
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
                            ?: "getevent stream on $devPath ended unexpectedly (exit=$exitCode)."
                        diagnosticRef.set(msg)
                        earlyFailureRef.compareAndSet(null, msg)
                        earlyDoneLatch.countDown()
                        onError(msg)
                    }
                } catch (e: Throwable) {
                    if (active.compareAndSet(true, false) && !reportedError) {
                        val msg = "Touch stream interrupted on $devPath: ${e.message ?: e.javaClass.simpleName}"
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
            readerThreadRef.set(thread)

            // Wait briefly to catch immediate SELinux/permission/ENODEV crashes before reporting OK
            if (startupVerifyMs > 0L) {
                earlyDoneLatch.await(startupVerifyMs, TimeUnit.MILLISECONDS)
            }
            val earlyErr = earlyFailureRef.get()
            if (earlyErr != null || !active.get() || !proc.isAlive) {
                val diag = earlyErr ?: "getevent exited immediately on $devPath (check SELinux / UID 2000 input permissions)."
                diagnosticRef.set(diag)
                stopReading()
                false
            } else {
                diagnosticRef.set("Passive capture streaming from $devPath")
                true
            }
        } catch (e: Throwable) {
            val diag = "Failed to start getevent on $devPath: ${e.message ?: e.javaClass.simpleName}"
            diagnosticRef.set(diag)
            onError(diag)
            false
        }
    }

    override fun stopReading() {
        active.set(false)
        processRef.getAndSet(null)?.let { reapProcess(it) }
        readerThreadRef.getAndSet(null)?.interrupt()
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
                val proc = ProcessBuilder("getevent", "-pl")
                    .redirectErrorStream(true)
                    .start()
                val output = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val exited = proc.waitFor(3, TimeUnit.SECONDS)
                if (!exited) {
                    proc.destroyForcibly()
                    return TouchProbeResult(null, "getevent -pl timed out after 3s.")
                }
                val exitCode = proc.exitValue()
                val cal = TouchscreenDeviceProber.parseGetEventDevices(output)
                if (cal != null && cal.isValid) {
                    TouchProbeResult(
                        calibration = cal,
                        diagnostic = "Detected ${cal.devicePath} (X:${cal.minX}..${cal.maxX}, Y:${cal.minY}..${cal.maxY})"
                    )
                } else {
                    val errLine = output.lineSequence()
                        .firstOrNull { looksLikePermissionOrDeviceError(it) }
                        ?.trim()
                    val diag = when {
                        errLine != null -> "getevent -pl denied/failed (exit=$exitCode): $errLine"
                        output.isBlank() -> "getevent -pl returned empty output (exit=$exitCode; possible SELinux restriction)."
                        else -> "No touchscreen reporting ABS_MT_POSITION_X/Y found in getevent -pl (exit=$exitCode)."
                    }
                    TouchProbeResult(null, diag)
                }
            } catch (t: Throwable) {
                TouchProbeResult(null, "getevent -pl invocation failed: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }
}
