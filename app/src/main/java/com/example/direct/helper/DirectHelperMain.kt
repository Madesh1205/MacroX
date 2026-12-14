package com.example.direct.helper

import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.example.direct.DirectCapabilities
import com.example.direct.DirectEngineStatus
import com.example.direct.protocol.DirectIpcProtocol
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates verifiable Binder registration handoff from [DirectHelperMain] into MacroX's
 * [com.example.direct.DirectBinderProvider], with bounded retry/recovery and explicit
 * registration status tracking (C3).
 */
internal class BinderRegistrationCoordinator(
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) },
    private val attemptRegister: () -> Boolean
) {
    private val registered = AtomicBoolean(false)

    val isRegistered: Boolean
        get() = registered.get()

    fun registerWithRetry(): Boolean {
        if (registered.get()) return true
        val attempts = maxAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            val ok = runCatching { attemptRegister() }.getOrDefault(false)
            if (ok) {
                registered.set(true)
                return true
            }
            if (attempt < attempts && retryDelayMs > 0L) {
                runCatching { sleepFn(retryDelayMs) }
            }
        }
        return false
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 5
        const val DEFAULT_RETRY_DELAY_MS = 400L
    }
}

/**
 * Shared privileged Direct Helper entry point packaged directly inside MacroX's own APK.
 * Launched identically by USB ADB and Wireless ADB via `app_process`.
 *
 * Verified CLI flags:
 * - `--check-entrypoint` -> prints `MACROX_DIRECT_HELPER_READY` and exits 0 (non-destructive probe)
 * - `--daemon --bind 127.0.0.1 --port 47821 --stdin-auth --channel USB_ADB|WIRELESS_ADB`
 *
 * Security & reliability guarantees (C3, C4, H2, H5):
 * - Session tokens are NEVER accepted on the command line and NEVER printed/logged.
 * - `--stdin-auth` STRICTLY rejects empty or malformed tokens (exits non-zero; never invents
 *   an unknown replacement token that leaves an orphaned daemon).
 * - External Binder ContentProvider references are ALWAYS released in `finally`.
 * - Verifiable Binder registration status is exposed via `macroxRegistered` in PING/GET_STATUS.
 */
object DirectHelperMain {
    const val ENTRYPOINT_READY_MARKER = "MACROX_DIRECT_HELPER_READY"
    const val HELPER_BOUND_PREFIX = "MACROX_HELPER_BOUND:"
    private const val PROVIDER_AUTHORITY = "com.aistudio.gamemacro.kqvnpx.direct.provider"

    /**
     * Resolves the 256-bit session token strictly according to launch mode.
     * - When [readTokenFromStdin] is true: ONLY returns the token if stdin supplies a valid
     *   64-character hex token; returns null on empty/malformed stdin so caller fails fast (C3).
     * - When [readTokenFromStdin] is false (standalone manual ADB launch): generates a fresh
     *   256-bit CSPRNG token in memory for Binder handoff.
     */
    internal fun resolveSessionToken(
        readTokenFromStdin: Boolean,
        stdinLineProvider: () -> String?
    ): String? {
        return if (readTokenFromStdin) {
            val candidate = runCatching { stdinLineProvider()?.trim() }.getOrNull()
            if (DirectIpcProtocol.isValidTokenFormat(candidate)) {
                candidate
            } else {
                null
            }
        } else {
            DirectIpcProtocol.generateSessionToken()
        }
    }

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
                        channelName = args[i + 1].trim().uppercase()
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

        val token = resolveSessionToken(readTokenFromStdin) {
            BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8)).readLine()
        }
        if (readTokenFromStdin) {
            // Release stdin FD immediately so any unlinked temp-file inode is reclaimed by the kernel.
            runCatching { System.`in`.close() }
        }
        if (token == null) {
            System.err.println("MACROX_HELPER_ERROR: --stdin-auth requires a valid 64-char hex 256-bit token on stdin.")
            System.err.flush()
            System.exit(2)
            return
        }

        try {
            runMainDaemon(
                port = port,
                token = token,
                channelName = channelName
            )
        } catch (t: Throwable) {
            System.err.println("MACROX_HELPER_ERROR: Unhandled startup error: ${t.javaClass.simpleName}: ${t.message}")
            System.err.flush()
            System.exit(4)
        }
    }

    private fun runMainDaemon(
        port: Int,
        token: String,
        channelName: String
    ) {
        val uid = runCatching { Process.myUid() }.getOrDefault(-1)
        val pid = runCatching { Process.myPid() }.getOrDefault(-1)
        val bootId = readKernelBootId()
        val sink = AndroidInputManagerSink()
        val injector = DirectTouchInjector(sink = sink)
        val touchSource = GetEventTouchStreamSource(
            initialProbe = TouchProbeResult(null, "Probing touchscreen device...")
        )
        val initialProbeDone = CountDownLatch(1)
        Thread({
            try {
                touchSource.reprobeCalibration()
            } finally {
                initialProbeDone.countDown()
            }
        }, "macrox-initial-touch-probe").apply {
            isDaemon = true
            start()
        }

        val boundPortRef = AtomicInteger(port)
        val registrationCoordinator = BinderRegistrationCoordinator(
            attemptRegister = {
                notifyMacroXViaBinder(
                    port = boundPortRef.get(),
                    token = token,
                    pid = pid,
                    uid = uid,
                    bootId = bootId,
                    channel = channelName
                )
            }
        )

        val lastReprobeMs = java.util.concurrent.atomic.AtomicLong(0L)
        val buildCapabilities: () -> DirectCapabilities = {
            if (initialProbeDone.count > 0L) {
                runCatching { initialProbeDone.await(2_600L, TimeUnit.MILLISECONDS) }
            }
            var cal = touchSource.calibration
            if ((cal == null || !cal.isValid) && initialProbeDone.count == 0L) {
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
        }

        val exitLatch = CountDownLatch(1)
        var server = DirectHelperServer(
            port = port,
            sessionToken = token,
            capabilitiesProvider = buildCapabilities,
            touchInjector = injector,
            rawTouchSource = touchSource,
            macroxRegisteredProvider = { registrationCoordinator.isRegistered },
            onShutdownRequested = { exitLatch.countDown() }
        )

        Runtime.getRuntime().addShutdownHook(
            Thread({
                server.stop()
                exitLatch.countDown()
            }, "macrox-direct-shutdown")
        )

        val actualPort = run {
            var boundPort: Int? = null
            var primaryErr: Throwable? = null
            val maxBindAttempts = if (port == 0) 1 else 4
            for (attempt in 1..maxBindAttempts) {
                try {
                    boundPort = server.start()
                    break
                } catch (err: Throwable) {
                    primaryErr = err
                    if (attempt < maxBindAttempts) {
                        // A previously pkill'd DirectHelperMain may still be releasing its loopback socket.
                        runCatching { Thread.sleep(150L) }
                    }
                }
            }
            if (boundPort != null) {
                boundPort
            } else {
                if (port == 0) {
                    System.err.println("MACROX_HELPER_ERROR: Failed to bind loopback IPC port 0: ${primaryErr?.message}")
                    System.err.flush()
                    System.exit(3)
                    return
                }
                val fallbackServer = DirectHelperServer(
                    port = 0,
                    sessionToken = token,
                    capabilitiesProvider = buildCapabilities,
                    touchInjector = injector,
                    rawTouchSource = touchSource,
                    macroxRegisteredProvider = { registrationCoordinator.isRegistered },
                    onShutdownRequested = { exitLatch.countDown() }
                )
                try {
                    val fallbackPort = fallbackServer.start()
                    server = fallbackServer
                    fallbackPort
                } catch (fallbackErr: Throwable) {
                    System.err.println("MACROX_HELPER_ERROR: Failed to bind loopback IPC port $port or ephemeral port: ${fallbackErr.message}")
                    System.err.flush()
                    System.exit(3)
                    return
                }
            }
        }

        boundPortRef.set(actualPort)
        println("$HELPER_BOUND_PREFIX$actualPort")
        System.out.flush()
        val registered = registrationCoordinator.registerWithRetry()
        if (!registered) {
            // Keep retrying gently in background in case MacroX is opened shortly after PC activation
            Thread({
                while (server.isRunning && !registrationCoordinator.isRegistered) {
                    runCatching { Thread.sleep(2_000L) }
                    if (!server.isRunning) break
                    registrationCoordinator.registerWithRetry()
                }
            }, "macrox-binder-retry").apply {
                isDaemon = true
                start()
            }
        }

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

    /**
     * Pushes the authenticated loopback session (port + 256-bit token + bootId) directly into
     * MacroX's [com.example.direct.DirectBinderProvider] via Android's kernel Binder driver.
     *
     * Guarantees (C3, H5):
     * - Verifies MacroX returned `accepted == true` in the reply Bundle.
     * - ALWAYS releases the external ContentProvider holder in `finally`.
     */
    internal fun notifyMacroXViaBinder(
        port: Int,
        token: String,
        pid: Int,
        uid: Int,
        bootId: String,
        channel: String
    ): Boolean {
        var am: Any? = null
        var tokenBinder: IBinder? = null
        var acquiredHolder = false
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val amBinder = getService.invoke(null, "activity") as? IBinder ?: return false
            val stubClass = Class.forName("android.app.IActivityManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            am = asInterface.invoke(null, amBinder) ?: return false

            tokenBinder = android.os.Binder()
            val holder = invokeGetContentProviderExternal(am, PROVIDER_AUTHORITY, tokenBinder) ?: return false
            acquiredHolder = true
            val providerField = holder.javaClass.getField("provider")
            val provider = providerField.get(holder) ?: return false

            val extras = Bundle().apply {
                putInt("port", port)
                putString("token", token)
                putInt("pid", pid)
                putInt("uid", uid)
                putString("bootId", bootId)
                putString("channel", channel)
            }

            val reply = invokeContentProviderCall(provider, extras)
            reply?.getBoolean("accepted", false) == true
        } catch (_: Throwable) {
            false
        } finally {
            if (acquiredHolder && am != null && tokenBinder != null) {
                releaseContentProviderExternal(am, PROVIDER_AUTHORITY, tokenBinder)
            }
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

    private fun releaseContentProviderExternal(
        am: Any,
        authority: String,
        tokenBinder: IBinder
    ) {
        val methods = am.javaClass.methods.filter {
            it.name == "removeContentProviderExternalAsUser" || it.name == "removeContentProviderExternal"
        }
        for (m in methods) {
            val params = m.parameterTypes
            val released = runCatching {
                when {
                    m.name == "removeContentProviderExternalAsUser" && params.size == 3 -> {
                        m.invoke(am, authority, tokenBinder, 0)
                        true
                    }
                    m.name == "removeContentProviderExternal" && params.size == 2 -> {
                        m.invoke(am, authority, tokenBinder)
                        true
                    }
                    else -> false
                }
            }.getOrDefault(false)
            if (released) return
        }
    }

    private fun invokeContentProviderCall(provider: Any, extras: Bundle): Bundle? {
        val callMethods = provider.javaClass.methods.filter { it.name == "call" }
        for (m in callMethods) {
            val params = m.parameterTypes
            val result = runCatching {
                when {
                    // Android 12+ AttributionSource overload: call(AttributionSource, authority, method, arg, extras)
                    params.size == 5 && params[0].name == "android.content.AttributionSource" -> {
                        val attrSource = buildShellAttributionSource()
                        m.invoke(provider, attrSource, PROVIDER_AUTHORITY, "REGISTER_SESSION", null, extras) as? Bundle
                    }
                    // Android 11: call(callingPkg, featureId, authority, method, arg, extras)
                    params.size == 6 -> {
                        m.invoke(provider, "com.android.shell", null, PROVIDER_AUTHORITY, "REGISTER_SESSION", null, extras) as? Bundle
                    }
                    // Android 10: call(callingPkg, authority, method, arg, extras)
                    params.size == 5 && params[0] == String::class.java -> {
                        m.invoke(provider, "com.android.shell", PROVIDER_AUTHORITY, "REGISTER_SESSION", null, extras) as? Bundle
                    }
                    else -> null
                }
            }.getOrNull()
            if (result != null) return result
        }
        return null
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
