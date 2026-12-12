package com.example.direct.activation

import android.os.Binder
import android.os.Parcel
import android.os.Process
import com.example.direct.DirectCapabilities
import com.example.direct.DirectEngineStatus
import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.capture.TouchscreenDeviceProber
import com.example.direct.helper.AndroidInputManagerSink
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.helper.RawTouchStreamSource
import com.example.direct.protocol.DirectIpcProtocol
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicReference

/**
 * Shizuku UserService entry point running inside a privileged UID 2000 (shell) or UID 0 (root)
 * process spawned by `Shizuku.bindUserService()`.
 *
 * Launches the EXACT same shared [DirectHelperServer], [DirectTouchInjector], and passive
 * `getevent` touchscreen reader as USB ADB and Wireless ADB activation, keeping one unified
 * Direct Helper engine across all three channels.
 */
class ShizukuDirectUserService : Binder() {

    private var server: DirectHelperServer? = null

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            TRANSACTION_START_HELPER -> {
                data.enforceInterface(INTERFACE_DESCRIPTOR)
                val requestedPort = data.readInt().coerceIn(1024, 65535)
                val token = data.readString().orEmpty()
                if (!DirectIpcProtocol.isValidTokenFormat(token)) {
                    reply?.writeNoException()
                    reply?.writeInt(0)
                    reply?.writeString("Invalid 256-bit session token.")
                    return true
                }

                val result = startSharedHelper(requestedPort, token)
                reply?.writeNoException()
                if (result.first > 0) {
                    reply?.writeInt(1)
                    reply?.writeInt(result.first) // actual bound port
                    reply?.writeInt(Process.myUid())
                    reply?.writeInt(Process.myPid())
                    reply?.writeString(result.second) // bootId
                } else {
                    reply?.writeInt(0)
                    reply?.writeString(result.second)
                }
                return true
            }

            TRANSACTION_STOP_HELPER -> {
                data.enforceInterface(INTERFACE_DESCRIPTOR)
                stopSharedHelper()
                reply?.writeNoException()
                reply?.writeInt(1)
                return true
            }

            TRANSACTION_DESTROY -> {
                data.enforceInterface(INTERFACE_DESCRIPTOR)
                stopSharedHelper()
                reply?.writeNoException()
                System.exit(0)
                return true
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun startSharedHelper(port: Int, token: String): Pair<Int, String> {
        stopSharedHelper()
        return try {
            val uid = Process.myUid()
            val pid = Process.myPid()
            val bootId = runCatching {
                File("/proc/sys/kernel/random/boot_id").readText(Charsets.UTF_8).trim()
            }.getOrDefault("")
            val calibration = probeTouchscreen()
            val sink = AndroidInputManagerSink()
            val injector = DirectTouchInjector(sink = sink)
            val touchSource = ShizukuGetEventSource(calibration)
            val caps = DirectCapabilities(
                canCaptureRawTouch = calibration != null && calibration.isValid,
                canInjectDirectTouch = injector.isAvailable && (uid == 2000 || uid == 0),
                touchDevicePath = calibration?.devicePath,
                axisMinX = calibration?.minX ?: 0,
                axisMaxX = calibration?.maxX ?: 0,
                axisMinY = calibration?.minY ?: 0,
                axisMaxY = calibration?.maxY ?: 0,
                helperUid = uid,
                helperPid = pid,
                bootId = bootId,
                protocolVersion = DirectIpcProtocol.PROTOCOL_VERSION
            )

            val newServer = DirectHelperServer(
                port = port,
                sessionToken = token,
                capabilitiesProvider = { caps },
                touchInjector = injector,
                rawTouchSource = touchSource
            )
            val boundPort = newServer.start()
            server = newServer
            boundPort to bootId
        } catch (e: Throwable) {
            0 to (e.message ?: "Failed to start Direct Helper inside Shizuku UserService.")
        }
    }

    private fun stopSharedHelper() {
        runCatching { server?.stop() }
        server = null
    }

    private fun probeTouchscreen(): TouchAxisCalibration? {
        return runCatching {
            val proc = ProcessBuilder("getevent", "-pl").redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            proc.waitFor()
            TouchscreenDeviceProber.parseGetEventDevices(out)
        }.getOrNull()
    }

    private class ShizukuGetEventSource(
        override val calibration: TouchAxisCalibration?
    ) : RawTouchStreamSource {
        private val procRef = AtomicReference<java.lang.Process?>(null)
        private val threadRef = AtomicReference<Thread?>(null)

        override fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean {
            val dev = calibration?.devicePath ?: return false
            stopReading()
            return try {
                val proc = ProcessBuilder("getevent", "-lt", dev).redirectErrorStream(true).start()
                procRef.set(proc)
                val t = Thread({
                    try {
                        BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { r ->
                            while (true) {
                                val line = r.readLine() ?: break
                                onLine(line)
                            }
                        }
                    } catch (e: Throwable) {
                        if (procRef.get() != null) onError(e.message ?: "Touch read stopped.")
                    }
                }, "macrox-shizuku-getevent").apply {
                    isDaemon = true
                    start()
                }
                threadRef.set(t)
                true
            } catch (e: Throwable) {
                onError(e.message ?: "Failed to open getevent.")
                false
            }
        }

        override fun stopReading() {
            procRef.getAndSet(null)?.let { runCatching { it.destroy() } }
            threadRef.getAndSet(null)?.interrupt()
        }
    }

    companion object {
        const val INTERFACE_DESCRIPTOR = "com.example.direct.activation.IShizukuDirectUserService"
        const val TRANSACTION_START_HELPER = FIRST_CALL_TRANSACTION + 1
        const val TRANSACTION_STOP_HELPER = FIRST_CALL_TRANSACTION + 2
        const val TRANSACTION_DESTROY = FIRST_CALL_TRANSACTION + 3
    }
}
