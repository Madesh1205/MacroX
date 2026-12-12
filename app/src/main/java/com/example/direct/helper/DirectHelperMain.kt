package com.example.direct.helper

import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.example.direct.DirectCapabilities
import com.example.direct.DirectEngineStatus
import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.capture.TouchscreenDeviceProber
import com.example.direct.protocol.DirectIpcProtocol
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * Passive Linux `getevent -lt` touchscreen reader running inside the UID 2000 Direct Helper.
 * Never calls EVIOCGRAB; physical touches continue to reach the foreground game normally.
 */
private class GetEventTouchStreamSource(
    override val calibration: TouchAxisCalibration?
) : RawTouchStreamSource {
    private val processRef = AtomicReference<java.lang.Process?>(null)
    private val readerThreadRef = AtomicReference<Thread?>(null)

    override fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean {
        val devPath = calibration?.devicePath ?: return false
        stopReading()
        return try {
            val proc = ProcessBuilder("getevent", "-lt", devPath)
                .redirectErrorStream(true)
                .start()
            processRef.set(proc)
            val thread = Thread({
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            onLine(line)
                        }
                    }
                } catch (e: Throwable) {
                    if (processRef.get() != null) {
                        onError(e.message ?: "Touch stream interrupted.")
                    }
                }
            }, "macrox-getevent-reader").apply {
                isDaemon = true
                start()
            }
            readerThreadRef.set(thread)
            true
        } catch (e: Throwable) {
            onError(e.message ?: "Failed to start getevent.")
            false
        }
    }

    override fun stopReading() {
        processRef.getAndSet(null)?.let { proc ->
            runCatching { proc.destroy() }
        }
        readerThreadRef.getAndSet(null)?.interrupt()
    }
}

/**
 * Shared privileged Direct Helper entry point packaged directly inside MacroX's own APK.
 * Launched identically by USB ADB, Wireless ADB, and Shizuku via `app_process`.
 *
 * Verified CLI flags:
 * - `--check-entrypoint` -> prints `MACROX_DIRECT_HELPER_READY` and exits 0 (non-destructive probe)
 * - `--daemon --bind 127.0.0.1 --port 47821 --stdin-auth --nice-name macrox_direct_helper`
 *
 * Security: Session tokens are NEVER accepted on the command line and NEVER printed/logged.
 */
object DirectHelperMain {
    const val ENTRYPOINT_READY_MARKER = "MACROX_DIRECT_HELPER_READY"
    private const val APP_PACKAGE = "com.aistudio.gamemacro.kqvnpx"
    private const val PROVIDER_AUTHORITY = "com.aistudio.gamemacro.kqvnpx.direct.provider"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.contains("--check-entrypoint")) {
            println(ENTRYPOINT_READY_MARKER)
            System.out.flush()
            return
        }

        var port = DirectEngineStatus.DEFAULT_IPC_PORT
        var readTokenFromStdin = false
        var channelName = "USB_ADB"

        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--port" -> {
                    if (i + 1 < args.size) {
                        port = args[i + 1].toIntOrNull()?.coerceIn(1024, 65535) ?: port
                        i++
                    }
                }
                "--stdin-auth" -> readTokenFromStdin = true
                "--channel" -> {
                    if (i + 1 < args.size) {
                        channelName = args[i + 1]
                        i++
                    }
                }
                "--nice-name" -> {
                    if (i + 1 < args.size) {
                        applyProcessName(args[i + 1])
                        i++
                    }
                }
            }
            i++
        }

        // Security: Read 256-bit token strictly from stdin (or generate fresh CSPRNG token if standalone)
        val token = if (readTokenFromStdin) {
            val line = runCatching {
                BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8)).readLine()?.trim()
            }.getOrNull()
            if (DirectIpcProtocol.isValidTokenFormat(line)) {
                line!!
            } else {
                DirectIpcProtocol.generateSessionToken()
            }
        } else {
            DirectIpcProtocol.generateSessionToken()
        }

        val uid = runCatching { Process.myUid() }.getOrDefault(-1)
        val pid = runCatching { Process.myPid() }.getOrDefault(-1)
        val bootId = readKernelBootId()
        val calibration = probeTouchscreenDevice()
        val sink = AndroidInputManagerSink()
        val injector = DirectTouchInjector(sink = sink)
        val touchSource = GetEventTouchStreamSource(calibration)

        val capabilities = DirectCapabilities(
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

        val exitLatch = CountDownLatch(1)
        val server = DirectHelperServer(
            port = port,
            sessionToken = token,
            capabilitiesProvider = { capabilities },
            touchInjector = injector,
            rawTouchSource = touchSource,
            onShutdownRequested = { exitLatch.countDown() }
        )

        Runtime.getRuntime().addShutdownHook(
            Thread({
                server.stop()
                exitLatch.countDown()
            }, "macrox-direct-shutdown")
        )

        val actualPort = try {
            server.start()
        } catch (_: Throwable) {
            System.exit(1)
            return
        }

        // Securely hand off session credentials to MacroX over kernel-UID-verified Android Binder
        notifyMacroXViaBinder(
            port = actualPort,
            token = token,
            pid = pid,
            uid = uid,
            bootId = bootId,
            channel = channelName
        )

        try {
            exitLatch.await()
        } catch (_: InterruptedException) {
            server.stop()
        }
    }

    private fun applyProcessName(niceName: String) {
        runCatching {
            val ddm = Class.forName("android.ddm.DdmHandleAppName")
            val m = ddm.getMethod("setAppName", String::class.java, Int::class.javaPrimitiveType)
            m.invoke(null, niceName, 0)
        }
        runCatching {
            val procClass = Process::class.java
            val m = procClass.getMethod("setArgV0", String::class.java)
            m.invoke(null, niceName)
        }
    }

    private fun readKernelBootId(): String {
        return runCatching {
            File("/proc/sys/kernel/random/boot_id").readText(Charsets.UTF_8).trim()
        }.getOrDefault("")
    }

    private fun probeTouchscreenDevice(): TouchAxisCalibration? {
        return runCatching {
            val proc = ProcessBuilder("getevent", "-pl")
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            proc.waitFor()
            TouchscreenDeviceProber.parseGetEventDevices(output)
        }.getOrNull()
    }

    /**
     * Pushes the authenticated loopback session (port + 256-bit token + bootId) directly into
     * MacroX's [com.example.direct.DirectBinderProvider] via Android's kernel Binder driver.
     * No CLI args, no log output, and no third-party app can impersonate UID 2000.
     */
    private fun notifyMacroXViaBinder(
        port: Int,
        token: String,
        pid: Int,
        uid: Int,
        bootId: String,
        channel: String
    ) {
        runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val amBinder = getService.invoke(null, "activity") as? IBinder ?: return
            val stubClass = Class.forName("android.app.IActivityManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val am = asInterface.invoke(null, amBinder) ?: return

            val tokenBinder = android.os.Binder()
            val holder = invokeGetContentProviderExternal(am, PROVIDER_AUTHORITY, tokenBinder) ?: return
            val providerField = holder.javaClass.getField("provider")
            val provider = providerField.get(holder) ?: return

            val extras = Bundle().apply {
                putInt("port", port)
                putString("token", token)
                putInt("pid", pid)
                putInt("uid", uid)
                putString("bootId", bootId)
                putString("channel", channel)
            }

            // Call IContentProvider.call across Android 10-16 signature variations
            invokeContentProviderCall(provider, extras)
        }
    }

    private fun invokeGetContentProviderExternal(
        am: Any,
        authority: String,
        tokenBinder: IBinder
    ): Any? {
        val methods = am.javaClass.methods.filter { it.name == "getContentProviderExternal" }
        for (m in methods) {
            val params = m.parameterTypes
            val result = runCatching {
                when (params.size) {
                    4 -> m.invoke(am, authority, 0, tokenBinder, "macrox_direct_helper")
                    3 -> m.invoke(am, authority, 0, tokenBinder)
                    else -> null
                }
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    private fun invokeContentProviderCall(provider: Any, extras: Bundle) {
        val callMethods = provider.javaClass.methods.filter { it.name == "call" }
        for (m in callMethods) {
            val params = m.parameterTypes
            val invoked = runCatching {
                when {
                    // Android 12+ AttributionSource overload: call(AttributionSource, authority, method, arg, extras)
                    params.size == 5 && params[0].name == "android.content.AttributionSource" -> {
                        val attrSource = buildShellAttributionSource()
                        m.invoke(provider, attrSource, PROVIDER_AUTHORITY, "REGISTER_SESSION", null, extras)
                        true
                    }
                    // Android 11: call(callingPkg, featureId, authority, method, arg, extras)
                    params.size == 6 -> {
                        m.invoke(provider, "com.android.shell", null, PROVIDER_AUTHORITY, "REGISTER_SESSION", null, extras)
                        true
                    }
                    // Android 10: call(callingPkg, authority, method, arg, extras)
                    params.size == 5 && params[0] == String::class.java -> {
                        m.invoke(provider, "com.android.shell", PROVIDER_AUTHORITY, "REGISTER_SESSION", null, extras)
                        true
                    }
                    else -> false
                }
            }.getOrDefault(false)
            if (invoked) return
        }
    }

    private fun buildShellAttributionSource(): Any? {
        return runCatching {
            val builderClass = Class.forName("android.content.AttributionSource\$Builder")
            val ctor = builderClass.getConstructor(Int::class.javaPrimitiveType)
            val builder = ctor.newInstance(Process.myUid())
            builderClass.getMethod("setPackageName", String::class.java).invoke(builder, "com.android.shell")
            builderClass.getMethod("build").invoke(builder)
        }.getOrNull()
    }
}
