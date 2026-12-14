package com.example.direct.activation

import android.content.Context
import android.os.Binder
import android.os.Parcel
import android.os.Process
import androidx.annotation.Keep
import com.example.direct.DirectCapabilities
import com.example.direct.helper.AndroidInputManagerSink
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.helper.GetEventTouchStreamSource
import com.example.direct.protocol.DirectIpcProtocol
import java.io.File

/**
 * Shizuku UserService entry point running inside a privileged UID 2000 (shell) or UID 0 (root)
 * process spawned by `Shizuku.bindUserService()`.
 *
 * Supports both Shizuku's `(Context)` constructor and the zero-arg constructor, handles
 * Shizuku's official `USER_SERVICE_TRANSACTION_destroy` (`16777115`) teardown contract cleanly,
 * and launches the EXACT same shared [DirectHelperServer], [DirectTouchInjector], and
 * [GetEventTouchStreamSource] as USB ADB and Wireless ADB activation.
 */
@Keep
class ShizukuDirectUserService() : Binder() {

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this()

    @Volatile
    private var server: DirectHelperServer? = null

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            TRANSACTION_START_HELPER -> {
                data.enforceInterface(INTERFACE_DESCRIPTOR)
                val requestedPort = data.readInt().coerceIn(0, 65535)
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

            SHIZUKU_TRANSACTION_DESTROY -> {
                // Shizuku UserServiceManager sends 16777115 using Shizuku's own interface descriptor,
                // so stop cleanly and return without enforceInterface(INTERFACE_DESCRIPTOR) mismatch.
                runCatching { data.readInt() }
                stopSharedHelper()
                reply?.writeNoException()
                scheduleProcessExit()
                return true
            }

            TRANSACTION_DESTROY -> {
                data.enforceInterface(INTERFACE_DESCRIPTOR)
                stopSharedHelper()
                reply?.writeNoException()
                scheduleProcessExit()
                return true
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun scheduleProcessExit() {
        // Exit asynchronously AFTER returning from onTransact so the Binder reply parcel
        // reaches Shizuku client cleanly without DeadObjectException.
        Thread({
            runCatching { Thread.sleep(100L) }
            System.exit(0)
        }, "macrox-shizuku-exit").apply {
            isDaemon = true
            start()
        }
    }

    private fun startSharedHelper(port: Int, token: String): Pair<Int, String> {
        stopSharedHelper()
        return try {
            val uid = Process.myUid()
            val pid = Process.myPid()
            val bootId = runCatching {
                File("/proc/sys/kernel/random/boot_id").readText(Charsets.UTF_8).trim()
            }.getOrDefault("")
            val probeResult = GetEventTouchStreamSource.probeTouchscreenDevice()
            val sink = AndroidInputManagerSink()
            val injector = DirectTouchInjector(sink = sink)
            val touchSource = GetEventTouchStreamSource(initialProbe = probeResult)

            val lastReprobeMs = java.util.concurrent.atomic.AtomicLong(0L)
            val buildServer = { targetPort: Int ->
                DirectHelperServer(
                    port = targetPort,
                    sessionToken = token,
                    capabilitiesProvider = {
                        var cal = touchSource.calibration
                        if (cal == null || !cal.isValid) {
                            val nowMs = System.currentTimeMillis()
                            val prevMs = lastReprobeMs.get()
                            if (nowMs - prevMs >= 10_000L && lastReprobeMs.compareAndSet(prevMs, nowMs)) {
                                cal = touchSource.reprobeCalibration()
                            }
                        }
                        DirectCapabilities(
                            canCaptureRawTouch = cal != null && cal.isValid,
                            canInjectDirectTouch = injector.isAvailable && (uid == 2000 || uid == 0),
                            touchDevicePath = cal?.devicePath,
                            axisMinX = cal?.minX ?: 0,
                            axisMaxX = cal?.maxX ?: 0,
                            axisMinY = cal?.minY ?: 0,
                            axisMaxY = cal?.maxY ?: 0,
                            helperUid = uid,
                            helperPid = pid,
                            bootId = bootId,
                            protocolVersion = DirectIpcProtocol.PROTOCOL_VERSION,
                            captureDiagnostic = touchSource.lastDiagnostic,
                            injectDiagnostic = injector.diagnosticNote
                        )
                    },
                    touchInjector = injector,
                    rawTouchSource = touchSource,
                    macroxRegisteredProvider = { true }
                )
            }

            // Try requested port first, fall back to an ephemeral loopback port if occupied
            val newServer = buildServer(port)
            val boundPort = try {
                newServer.start()
            } catch (_: Throwable) {
                if (port == 0) throw IllegalStateException("Failed to bind ephemeral loopback port.")
                val fallbackServer = buildServer(0)
                val p = fallbackServer.start()
                server = fallbackServer
                return p to bootId
            }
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

    companion object {
        const val INTERFACE_DESCRIPTOR = "com.example.direct.activation.IShizukuDirectUserService"
        const val TRANSACTION_START_HELPER = FIRST_CALL_TRANSACTION + 1
        const val TRANSACTION_STOP_HELPER = FIRST_CALL_TRANSACTION + 2
        const val TRANSACTION_DESTROY = FIRST_CALL_TRANSACTION + 3
        // Matches rikka.shizuku.ShizukuApiConstants.USER_SERVICE_TRANSACTION_destroy (16777115)
        const val SHIZUKU_TRANSACTION_DESTROY = 16777115
    }
}
