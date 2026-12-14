package com.example.direct.activation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.example.BuildConfig
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectConnectResult
import com.example.direct.DirectEngine
import com.example.direct.DirectEngineStatus
import com.example.direct.DirectSessionRegistry
import com.example.direct.adb.AdbTlsClient
import com.example.direct.helper.DirectHelperMain
import com.example.direct.protocol.DirectIpcProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class ShizukuStatusSnapshot(
    val isInstalled: Boolean = false,
    val isBinderRunning: Boolean = false,
    val isPermissionGranted: Boolean = false,
    val shouldShowPermissionRationale: Boolean = false,
    val isPreV11: Boolean = false,
    val shizukuUid: Int = -1,
    val isActivating: Boolean = false,
    val activationStage: String? = null,
    val lastError: String? = null,
    val statusDetail: String = "Checking Shizuku status..."
) {
    val isReadyToActivate: Boolean
        get() = isInstalled && isBinderRunning && isPermissionGranted && !isPreV11
}

/**
 * Seam for Shizuku UserService binding & IPC so timeout recovery and non-daemon fallback
 * retry behavior can be verified deterministically in JVM unit tests.
 */
internal interface ShizukuBindGateway {
    fun buildUserServiceArgs(
        packageName: String,
        className: String,
        daemon: Boolean,
        tag: String,
        processSuffix: String,
        versionCode: Int
    ): Any

    fun bindUserService(args: Any, conn: ServiceConnection)
    fun unbindUserService(args: Any, conn: ServiceConnection, remove: Boolean)
    fun isBinderAlive(binder: IBinder): Boolean
    fun startHelperOverBinder(binder: IBinder, requestedPort: Int, token: String): Pair<Int, String>
    fun stopHelperOverBinder(binder: IBinder)

    /**
     * Fallback direct shell launcher using `IShizukuService.newProcess` when OEM ROMs block
     * `Shizuku.bindUserService()`. Returns `null` when launch command succeeds, or an error string.
     */
    fun launchViaNewProcess(
        packageName: String,
        apkPath: String?,
        helperClass: String,
        processTag: String,
        ipcPort: Int,
        token: String
    ): String? = "Shizuku direct process fallback unavailable."
}

internal object SystemShizukuBindGateway : ShizukuBindGateway {
    override fun buildUserServiceArgs(
        packageName: String,
        className: String,
        daemon: Boolean,
        tag: String,
        processSuffix: String,
        versionCode: Int
    ): Any {
        // CRITICAL: Always force debuggable(false)! Setting debuggable(true) injects ART/JDWP
        // debugger options into the UID 2000 app_process command, which hangs or fails on Android 12-15+.
        return Shizuku.UserServiceArgs(ComponentName(packageName, className))
            .daemon(daemon)
            .tag(tag)
            .processNameSuffix(processSuffix)
            .debuggable(false)
            .version(versionCode)
    }

    override fun bindUserService(args: Any, conn: ServiceConnection) {
        Shizuku.bindUserService(args as Shizuku.UserServiceArgs, conn)
    }

    override fun unbindUserService(args: Any, conn: ServiceConnection, remove: Boolean) {
        val ua = args as Shizuku.UserServiceArgs
        // Shizuku 13.1.5 unbindUserService(..., true) only notifies server without removing
        // local ServiceConnection entries from ShizukuServiceConnections unless remove=false runs too.
        if (remove) {
            runCatching { Shizuku.unbindUserService(ua, conn, false) }
        }
        Shizuku.unbindUserService(ua, conn, remove)
    }

    override fun isBinderAlive(binder: IBinder): Boolean {
        return runCatching { binder.isBinderAlive && binder.pingBinder() }.getOrDefault(false)
    }

    override fun startHelperOverBinder(binder: IBinder, requestedPort: Int, token: String): Pair<Int, String> {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuDirectUserService.INTERFACE_DESCRIPTOR)
            data.writeInt(requestedPort)
            data.writeString(token)
            binder.transact(ShizukuDirectUserService.TRANSACTION_START_HELPER, data, reply, 0)
            reply.readException()
            val ok = reply.readInt() == 1
            if (ok) {
                val boundPort = reply.readInt()
                reply.readInt() // uid
                reply.readInt() // pid
                val bootId = reply.readString().orEmpty()
                boundPort to bootId
            } else {
                val err = reply.readString() ?: "Shizuku Direct Helper failed to start."
                0 to err
            }
        } catch (e: Throwable) {
            0 to (e.message ?: "Shizuku Binder transaction failed.")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun stopHelperOverBinder(binder: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShizukuDirectUserService.INTERFACE_DESCRIPTOR)
            binder.transact(ShizukuDirectUserService.TRANSACTION_STOP_HELPER, data, reply, 0)
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun launchViaNewProcess(
        packageName: String,
        apkPath: String?,
        helperClass: String,
        processTag: String,
        ipcPort: Int,
        token: String
    ): String? {
        val shizukuBinder = Shizuku.getBinder()
            ?: return "Shizuku service binder is unavailable."
        val service = IShizukuService.Stub.asInterface(shizukuBinder)
            ?: return "Failed to attach to IShizukuService interface."
        val script = AdbTlsClient.buildHelperLaunchScript(
            appPackage = packageName,
            helperClass = helperClass,
            processTag = processTag,
            ipcPort = ipcPort,
            channel = "SHIZUKU",
            fallbackApkPath = apkPath
        )
        var proc: moe.shizuku.server.IRemoteProcess? = null
        var launchConfirmed = false
        return try {
            proc = service.newProcess(arrayOf("sh", "-c", script), null, null)
                ?: return "Shizuku returned null remote process."
            ParcelFileDescriptor.AutoCloseOutputStream(proc.outputStream).use { os ->
                os.write("$token\n".toByteArray(Charsets.UTF_8))
                os.flush()
            }

            val stdoutBuf = StringBuilder()
            val stderrBuf = StringBuilder()
            val outThread = Thread({
                runCatching {
                    ParcelFileDescriptor.AutoCloseInputStream(proc.inputStream).use { ins ->
                        BufferedReader(InputStreamReader(ins, Charsets.UTF_8)).use { reader ->
                            stdoutBuf.append(reader.readText())
                        }
                    }
                }
            }, "macrox-shizuku-stdout").apply { isDaemon = true; start() }

            val errThread = Thread({
                runCatching {
                    ParcelFileDescriptor.AutoCloseInputStream(proc.errorStream).use { err ->
                        BufferedReader(InputStreamReader(err, Charsets.UTF_8)).use { reader ->
                            stderrBuf.append(reader.readText())
                        }
                    }
                }
            }, "macrox-shizuku-stderr").apply { isDaemon = true; start() }

            runCatching { proc.waitForTimeout(7_000L, TimeUnit.MILLISECONDS.toString()) }
            runCatching { outThread.join(1_500L) }
            runCatching { errThread.join(500L) }

            val stdout = stdoutBuf.toString()
            val stderr = stderrBuf.toString()
            val launchFailure = AdbTlsClient.parseLaunchFailure(stdout, token)

            when {
                stdout.contains(AdbTlsClient.LAUNCH_MISSING_APK_MARKER) ->
                    "Could not locate MacroX APK path via pm path inside Shizuku shell."
                launchFailure != null ->
                    "Shizuku Direct Helper failed to start: $launchFailure"
                stdout.contains(AdbTlsClient.LAUNCH_OK_MARKER) -> {
                    launchConfirmed = true
                    null
                }
                else -> {
                    val detail = (stderr.ifBlank { stdout }).replace(token, "[REDACTED]").trim().take(180)
                    if (detail.isNotEmpty()) {
                        "Shizuku shell launch did not confirm startup: $detail"
                    } else {
                        "Shizuku shell launch produced no startup confirmation."
                    }
                }
            }
        } catch (e: Throwable) {
            "Shizuku direct process launch failed: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            // Only forcibly terminate remote shell when launch did NOT confirm,
            // avoiding any signal/hangup risk to a freshly spawned background helper.
            if (!launchConfirmed) {
                runCatching { proc?.destroy() }
            }
        }
    }
}

/**
 * Manages official Shizuku detection, permission request, and `Shizuku.bindUserService()`
 * lifecycle to launch MacroX's shared Direct Helper in UID 2000 (shell) or UID 0 (root).
 *
 * Fixes prior UserService stalls / timeouts:
 * - Forces `.debuggable(false)` so UID 2000 `app_process` never waits on JDWP/debugger flags.
 * - Uses explicit `.tag(...)` identifiers and purges timed-out or dead bindings via `unbindUserService(..., true)`.
 * - Retries automatically with a fresh non-daemon tag if daemon reuse stalls on an OEM ROM.
 * - Serializes concurrent activation taps via a [Mutex] and exposes granular stage diagnostics.
 */
class ShizukuActivationManager internal constructor(
    private val packageName: String,
    private val apkPath: String?,
    private val versionCode: Int,
    private val directEngine: DirectEngine,
    private val gateway: ShizukuBindGateway,
    private val statusProbe: (() -> ShizukuStatusSnapshot)? = null,
    private val requestPermissionAction: (() -> Boolean)? = null,
    private val openAppAction: (() -> Boolean)? = null,
    private val bindTimeoutMs: Long = DEFAULT_BIND_TIMEOUT_MS,
    private val registerSystemListeners: Boolean = true
) {

    constructor(context: Context, directEngine: DirectEngine) : this(
        packageName = context.packageName,
        apkPath = runCatching { context.applicationInfo.sourceDir }.getOrNull(),
        versionCode = BuildConfig.VERSION_CODE,
        directEngine = directEngine,
        gateway = SystemShizukuBindGateway,
        statusProbe = { queryLiveStatus(context.applicationContext) },
        requestPermissionAction = {
            runCatching {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
                true
            }.getOrDefault(false)
        },
        openAppAction = {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (launchIntent == null) {
                false
            } else {
                runCatching {
                    context.startActivity(launchIntent)
                    true
                }.getOrDefault(false)
            }
        },
        bindTimeoutMs = DEFAULT_BIND_TIMEOUT_MS,
        registerSystemListeners = true
    )

    private val activationMutex = Mutex()
    private val sessionSeq = AtomicInteger(0)

    private val _shizukuStatus = MutableStateFlow(ShizukuStatusSnapshot())
    val shizukuStatus: StateFlow<ShizukuStatusSnapshot> = _shizukuStatus.asStateFlow()

    @Volatile
    private var boundServiceBinder: IBinder? = null

    @Volatile
    private var activeServiceArgs: Any? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { refreshStatus() }
    private val binderDeadListener = Shizuku.OnBinderDeadListener { refreshStatus() }
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            val fresh = refreshStatus()
            if (grantResult != PackageManager.PERMISSION_GRANTED && !fresh.isPermissionGranted) {
                val msg = if (fresh.shouldShowPermissionRationale) {
                    "Shizuku permission denied ('Don't ask again'). Open Shizuku -> Authorized applications -> enable MacroX."
                } else {
                    "Shizuku permission denied. Tap Grant Shizuku Permission and choose 'Allow all the time'."
                }
                _shizukuStatus.update { it.copy(lastError = msg) }
            } else if (grantResult == PackageManager.PERMISSION_GRANTED) {
                _shizukuStatus.update { it.copy(lastError = null) }
            }
        }
    }

    init {
        if (registerSystemListeners) {
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionListener)
            }
        }
        refreshStatus()
    }

    fun close() {
        if (registerSystemListeners) {
            runCatching {
                Shizuku.removeBinderReceivedListener(binderReceivedListener)
                Shizuku.removeBinderDeadListener(binderDeadListener)
                Shizuku.removeRequestPermissionResultListener(permissionListener)
            }
        }
        unbindUserService(destroy = false)
    }

    fun refreshStatus(): ShizukuStatusSnapshot {
        val fresh = runCatching {
            statusProbe?.invoke() ?: ShizukuStatusSnapshot()
        }.getOrElse { ShizukuStatusSnapshot() }

        _shizukuStatus.update { prev ->
            fresh.copy(
                isActivating = prev.isActivating,
                activationStage = prev.activationStage,
                lastError = if (fresh.isReadyToActivate) prev.lastError else null
            )
        }
        return _shizukuStatus.value
    }

    fun requestPermission(): Boolean {
        val status = refreshStatus()
        if (!status.isBinderRunning || status.isPreV11) return false
        if (status.isPermissionGranted) return true
        if (status.shouldShowPermissionRationale) {
            _shizukuStatus.update {
                it.copy(
                    lastError = "Shizuku permission was previously denied. Open Shizuku -> Authorized applications -> enable MacroX."
                )
            }
            return false
        }
        return requestPermissionAction?.invoke() ?: false
    }

    fun openShizukuApp(): Boolean {
        return openAppAction?.invoke() ?: false
    }

    suspend fun activateDirectHelper(): DirectConnectResult = activationMutex.withLock {
        val status = refreshStatus()
        if (!status.isInstalled) {
            val msg = "Shizuku is not installed."
            _shizukuStatus.update { it.copy(isActivating = false, activationStage = null, lastError = msg) }
            return@withLock DirectConnectResult.Failed(msg)
        }
        if (!status.isBinderRunning) {
            val msg = "Shizuku service is not running. Open Shizuku and start it first."
            _shizukuStatus.update { it.copy(isActivating = false, activationStage = null, lastError = msg) }
            return@withLock DirectConnectResult.Failed(msg)
        }
        if (status.isPreV11) {
            val msg = "Installed Shizuku version is too old (pre-v11). Update Shizuku from GitHub or Play Store."
            _shizukuStatus.update { it.copy(isActivating = false, activationStage = null, lastError = msg) }
            return@withLock DirectConnectResult.Failed(msg)
        }
        if (!status.isPermissionGranted) {
            val msg = if (status.shouldShowPermissionRationale) {
                "Shizuku permission was denied ('Don't ask again'). Open Shizuku -> Authorized applications -> enable MacroX, then return here."
            } else {
                requestPermission()
                "Grant Shizuku permission when prompted, then tap Activate again."
            }
            _shizukuStatus.update { it.copy(isActivating = false, activationStage = null, lastError = msg) }
            return@withLock DirectConnectResult.Failed(msg)
        }

        _shizukuStatus.update {
            it.copy(
                isActivating = true,
                activationStage = "Preparing Shizuku Direct Helper...",
                lastError = null
            )
        }

        try {
            // Clear any previous wedged binding before starting a fresh bind attempt
            unbindUserService(destroy = false)

            val token = DirectIpcProtocol.generateSessionToken()

            // Attempt 1: Persistent daemon UserService (debuggable=false, versioned tag)
            val daemonTag = "macrox_direct_daemon_v$versionCode"
            var bindResult = bindAndStartAttempt(
                daemon = true,
                tag = daemonTag,
                processSuffix = "direct_helper",
                stageLabel = "Binding Shizuku UserService (UID 2000)...",
                port = DirectEngineStatus.DEFAULT_IPC_PORT,
                token = token
            )

            // Attempt 2: Purge potentially wedged daemon entry and retry with a fresh non-daemon tag
            if (bindResult.error != null) {
                _shizukuStatus.update {
                    it.copy(activationStage = "Resetting stale Shizuku binding and retrying...")
                }
                unbindUserService(destroy = true)
                delay(200L)

                val nonce = sessionSeq.incrementAndGet()
                bindResult = bindAndStartAttempt(
                    daemon = false,
                    tag = "macrox_direct_s${versionCode}_$nonce",
                    processSuffix = "direct_helper_$nonce",
                    stageLabel = "Retrying direct Shizuku UserService session...",
                    port = DirectEngineStatus.DEFAULT_IPC_PORT,
                    token = token,
                    timeoutOverrideMs = minOf(bindTimeoutMs, 3_000L)
                )
            }

            if (bindResult.error == null && bindResult.boundPort > 0) {
                _shizukuStatus.update {
                    it.copy(activationStage = "Verifying loopback IPC on port ${bindResult.boundPort}...")
                }

                val connectRes = directEngine.connect(
                    port = bindResult.boundPort,
                    token = token,
                    channel = DirectActivationChannel.SHIZUKU
                )

                if (connectRes is DirectConnectResult.Connected) {
                    _shizukuStatus.update {
                        it.copy(isActivating = false, activationStage = null, lastError = null)
                    }
                    return@withLock connectRes
                }
                unbindUserService(destroy = true)
                val connectErr = (connectRes as? DirectConnectResult.Failed)?.reason
                    ?: "Loopback IPC verification failed."
                _shizukuStatus.update {
                    it.copy(isActivating = false, activationStage = null, lastError = connectErr)
                }
                return@withLock DirectConnectResult.Failed(connectErr)
            }

            // Attempt 3: Shizuku IShizukuService.newProcess direct shell launch of DirectHelperMain
            // Bypasses OEM LoadedApk/UserService restrictions cleanly while remaining UID 2000/0.
            unbindUserService(destroy = true)
            _shizukuStatus.update {
                it.copy(activationStage = "UserService unavailable — launching Direct Helper via Shizuku shell...")
            }

            val newProcessRes = launchAndConnectViaNewProcess(
                userServiceError = bindResult.error,
                port = DirectEngineStatus.DEFAULT_IPC_PORT,
                token = token
            )
            if (newProcessRes is DirectConnectResult.Failed) {
                _shizukuStatus.update {
                    it.copy(isActivating = false, activationStage = null, lastError = newProcessRes.reason)
                }
            } else {
                _shizukuStatus.update {
                    it.copy(isActivating = false, activationStage = null, lastError = null)
                }
            }
            newProcessRes
        } catch (t: Throwable) {
            val msg = t.message ?: "Shizuku activation failed."
            unbindUserService(destroy = true)
            _shizukuStatus.update {
                it.copy(isActivating = false, activationStage = null, lastError = msg)
            }
            DirectConnectResult.Failed(msg)
        }
    }

    private suspend fun launchAndConnectViaNewProcess(
        userServiceError: String?,
        port: Int,
        token: String
    ): DirectConnectResult {
        if (directEngine.status.value.isActive) {
            runCatching { directEngine.disconnect(shutdownHelper = true) }
        }

        val launchErr = withContext(Dispatchers.IO) {
            gateway.launchViaNewProcess(
                packageName = packageName,
                apkPath = apkPath,
                helperClass = DirectHelperMain::class.java.name,
                processTag = UsbAdbActivationHelper.HELPER_PROCESS_TAG,
                ipcPort = port,
                token = token
            )
        }

        if (launchErr != null) {
            val combined = if (!userServiceError.isNullOrBlank()) {
                "$userServiceError\nShell fallback: $launchErr"
            } else {
                launchErr
            }
            return DirectConnectResult.Failed(combined)
        }

        _shizukuStatus.update {
            it.copy(activationStage = "Waiting for Shizuku Direct Helper loopback IPC...")
        }

        var lastConnectRes: DirectConnectResult =
            DirectConnectResult.Failed("Timed out waiting for Direct Helper loopback IPC on port $port.")
        for (attempt in 1..16) {
            if (directEngine.status.value.isActive) {
                return DirectConnectResult.Connected(directEngine.status.value)
            }
            val candidatePort = DirectSessionRegistry.latestSession.value
                ?.takeIf { it.token == token }
                ?.port
                ?: port
            val connectRes = directEngine.connect(
                port = candidatePort,
                token = token,
                channel = DirectActivationChannel.SHIZUKU
            )
            if (connectRes is DirectConnectResult.Connected) {
                return connectRes
            }
            lastConnectRes = connectRes
            delay(250L)
        }

        val connectReason = (lastConnectRes as? DirectConnectResult.Failed)?.reason
            ?: "Shizuku Direct Helper did not respond on loopback port $port."
        val combined = if (!userServiceError.isNullOrBlank()) {
            "$connectReason (after UserService error: $userServiceError)"
        } else {
            connectReason
        }
        return DirectConnectResult.Failed(combined)
    }

    private data class BindAttemptResult(
        val boundPort: Int = 0,
        val error: String? = null
    )

    private suspend fun bindAndStartAttempt(
        daemon: Boolean,
        tag: String,
        processSuffix: String,
        stageLabel: String,
        port: Int,
        token: String,
        timeoutOverrideMs: Long = bindTimeoutMs
    ): BindAttemptResult {
        _shizukuStatus.update { it.copy(activationStage = stageLabel) }

        val binderDeferred = CompletableDeferred<IBinder?>()
        val args = gateway.buildUserServiceArgs(
            packageName = packageName,
            className = ShizukuDirectUserService::class.java.name,
            daemon = daemon,
            tag = tag,
            processSuffix = processSuffix,
            versionCode = versionCode
        )

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                boundServiceBinder = service
                if (!binderDeferred.isCompleted) binderDeferred.complete(service)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (boundServiceBinder != null) boundServiceBinder = null
                if (!binderDeferred.isCompleted) binderDeferred.complete(null)
            }
        }

        activeServiceArgs = args
        activeConnection = conn

        try {
            gateway.bindUserService(args, conn)
        } catch (e: Throwable) {
            runCatching { gateway.unbindUserService(args, conn, false) }
            clearActiveBindingRefs(conn)
            return BindAttemptResult(error = "Shizuku bindUserService failed: ${e.message ?: e.javaClass.simpleName}")
        }

        val effectiveTimeout = timeoutOverrideMs.coerceAtLeast(1L)
        val binder = withTimeoutOrNull(effectiveTimeout) { binderDeferred.await() }
        if (binder == null) {
            // CRITICAL: Always unbind timed-out requests so ShizukuServiceConnections does not leak
            // a stale pending connection that blocks subsequent activations.
            runCatching { gateway.unbindUserService(args, conn, daemon) }
            clearActiveBindingRefs(conn)
            return BindAttemptResult(
                error = "Timed out (${(effectiveTimeout / 1000L).coerceAtLeast(1L)}s) waiting for Shizuku UserService. Disable battery optimization for Shizuku & MacroX if it keeps restarting."
            )
        }

        if (!gateway.isBinderAlive(binder)) {
            runCatching { gateway.unbindUserService(args, conn, true) }
            clearActiveBindingRefs(conn)
            return BindAttemptResult(error = "Shizuku UserService binder disconnected before startup.")
        }

        _shizukuStatus.update { it.copy(activationStage = "Starting Direct Helper server inside UID ${it.shizukuUid.coerceAtLeast(2000)}...") }

        val startOutcome = withContext(Dispatchers.IO) {
            gateway.startHelperOverBinder(binder, port, token)
        }
        return if (startOutcome.first > 0) {
            BindAttemptResult(boundPort = startOutcome.first)
        } else {
            BindAttemptResult(error = startOutcome.second)
        }
    }

    private fun clearActiveBindingRefs(conn: ServiceConnection) {
        if (activeConnection === conn) {
            boundServiceBinder = null
            activeServiceArgs = null
            activeConnection = null
        }
    }

    fun unbindUserService(destroy: Boolean = true) {
        val binder = boundServiceBinder
        if (destroy && binder != null) {
            runCatching { gateway.stopHelperOverBinder(binder) }
        }
        val args = activeServiceArgs
        val conn = activeConnection
        if (args != null && conn != null) {
            runCatching { gateway.unbindUserService(args, conn, destroy) }
        }
        boundServiceBinder = null
        activeServiceArgs = null
        activeConnection = null
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 47821
        const val DEFAULT_BIND_TIMEOUT_MS = 4_000L

        private fun queryLiveStatus(context: Context): ShizukuStatusSnapshot {
            val installed = isShizukuAppInstalled(context)
            val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            val preV11 = if (binderAlive) {
                runCatching { Shizuku.isPreV11() }.getOrDefault(false)
            } else {
                false
            }
            val granted = if (binderAlive && !preV11) {
                runCatching {
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
            } else {
                false
            }
            val showRationale = if (binderAlive && !preV11 && !granted) {
                runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)
            } else {
                false
            }
            val uid = if (binderAlive) {
                runCatching { Shizuku.getUid() }.getOrDefault(-1)
            } else {
                -1
            }

            val uidText = if (uid >= 0) " (UID $uid)" else ""
            val detail = when {
                !installed -> "Shizuku app is not installed on this device."
                !binderAlive -> "Shizuku is installed, but its service is not running. Open Shizuku and start it first."
                preV11 -> "Shizuku server is pre-v11 and unsupported. Update Shizuku to v11+ from GitHub or Play Store."
                !granted && showRationale -> "Shizuku permission denied ('Don't ask again'). Open Shizuku -> Authorized applications -> enable MacroX."
                !granted -> "Shizuku is running$uidText. Grant MacroX permission to activate Direct Mode."
                else -> "Shizuku ready$uidText. Tap Activate to start MacroX Direct Helper."
            }

            return ShizukuStatusSnapshot(
                isInstalled = installed,
                isBinderRunning = binderAlive,
                isPermissionGranted = granted,
                shouldShowPermissionRationale = showRationale,
                isPreV11 = preV11,
                shizukuUid = uid,
                statusDetail = detail
            )
        }

        private fun isShizukuAppInstalled(context: Context): Boolean {
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getPackageInfo(
                        SHIZUKU_PACKAGE,
                        PackageManager.PackageInfoFlags.of(0)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
                }
                true
            }.getOrDefault(false)
        }
    }
}
