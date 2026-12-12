package com.example.direct.activation

import android.os.Binder
import android.os.Parcel
import android.os.Process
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
 * Launches the EXACT same shared [DirectHelperServer], [DirectTouchInjector], and
 * [GetEventTouchStreamSource] as USB ADB and Wireless ADB activation, keeping one unified
 * Direct Helper engine across all three channels.
 */
class ShizukuDirectUserService : Binder() {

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

            TRANSACTION_DESTROY -> {
                data.enforceInterface(INTERFACE_DESCRIPTOR)
                stopSharedHelper()
                reply?.writeNoException()
                // M6 FIX: Exit asynchronously AFTER returning from onTransact so the Binder
                // reply parcel reaches Shizuku client cleanly without DeadObjectException.
                Thread({
                    runCatching { Thread.sleep(100L) }
                    System.exit(0)
                }, "macrox-shizuku-exit").apply {
                    isDaemon = true
                    start()
                }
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
            val probeResult = GetEventTouchStreamSource.probeTouchscreenDevice()
            val sink = AndroidInputManagerSink()
            val injector = DirectTouchInjector(sink = sink)
            val touchSource = GetEventTouchStreamSource(initialProbe = probeResult)

            val buildServer = { targetPort: Int ->
                DirectHelperServer(
                    port = targetPort,
                    sessionToken = token,
                    capabilitiesProvider = {
                        val cal = touchSource.calibration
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

            // M1: Try requested port first, fall back to an ephemeral loopback port if occupied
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
    }
}
