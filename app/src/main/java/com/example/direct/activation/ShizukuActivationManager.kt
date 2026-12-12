package com.example.direct.activation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import com.example.BuildConfig
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectConnectResult
import com.example.direct.DirectEngine
import com.example.direct.DirectEngineStatus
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
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicInteger

data class ShizukuStatusSnapshot(
    val isInstalled: Boolean = false,
    val isBinderRunning: Boolean = false,
    val isPermissionGranted: Boolean = false,
    val shizukuUid: Int = -1,
    val isActivating: Boolean = false,
    val activationStage: String? = null,
    val lastError: String? = null,
    val statusDetail: String = "Checking Shizuku status..."
) {
    val isReadyToActivate: Boolean
        get() = isInstalled && isBinderRunning && isPermissionGranted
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
        Shizuku.unbindUserService(args as Shizuku.UserServiceArgs, conn, remove)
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
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            refreshStatus()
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
        if (!status.isBinderRunning) return false
        if (status.isPermissionGranted) return true
        return requestPermissionAction?.invoke() ?: false
    }

    fun openShizukuApp(): Boolean {
        return openAppAction?.invoke() ?: false
    }

    suspend fun activateDirectHelper(): DirectConnectResult = activationMutex.withLock {
        val status = refreshStatus()
        if (!status.isInstalled) {
            return@withLock DirectConnectResult.Failed("Shizuku is not installed.")
        }
        if (!status.isBinderRunning) {
            return@withLock DirectConnectResult.Failed("Shizuku service is not running. Start Shizuku first.")
        }
        if (!status.isPermissionGranted) {
            requestPermission()
            return@withLock DirectConnectResult.Failed("Grant Shizuku permission when prompted, then tap Activate again.")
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
                delay(250L)

                val nonce = sessionSeq.incrementAndGet()
                bindResult = bindAndStartAttempt(
                    daemon = false,
                    tag = "macrox_direct_s${versionCode}_$nonce",
                    processSuffix = "direct_helper_$nonce",
                    stageLabel = "Retrying direct Shizuku session...",
                    port = DirectEngineStatus.DEFAULT_IPC_PORT,
                    token = token
                )
            }

            if (bindResult.error != null || bindResult.boundPort <= 0) {
                val err = bindResult.error ?: "Timed out waiting for Shizuku UserService to start."
                unbindUserService(destroy = true)
                _shizukuStatus.update {
                    it.copy(isActivating = false, activationStage = null, lastError = err)
                }
                return@withLock DirectConnectResult.Failed(err)
            }

            _shizukuStatus.update {
                it.copy(activationStage = "Verifying loopback IPC on port ${bindResult.boundPort}...")
            }

            val connectRes = directEngine.connect(
                port = bindResult.boundPort,
                token = token,
                channel = DirectActivationChannel.SHIZUKU
            )

            if (connectRes is DirectConnectResult.Failed) {
                unbindUserService(destroy = true)
                _shizukuStatus.update {
                    it.copy(isActivating = false, activationStage = null, lastError = connectRes.reason)
                }
            } else {
                _shizukuStatus.update {
                    it.copy(isActivating = false, activationStage = null, lastError = null)
                }
            }
            connectRes
        } catch (t: Throwable) {
            val msg = t.message ?: "Shizuku activation failed."
            unbindUserService(destroy = true)
            _shizukuStatus.update {
                it.copy(isActivating = false, activationStage = null, lastError = msg)
            }
            DirectConnectResult.Failed(msg)
        }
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
        token: String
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

        val binder = withTimeoutOrNull(bindTimeoutMs) { binderDeferred.await() }
        if (binder == null) {
            // CRITICAL: Always unbind timed-out requests so ShizukuServiceConnections does not leak
            // a stale pending connection that blocks subsequent activations.
            runCatching { gateway.unbindUserService(args, conn, daemon) }
            clearActiveBindingRefs(conn)
            return BindAttemptResult(
                error = "Timed out (${bindTimeoutMs / 1000}s) waiting for Shizuku UserService. Disable battery optimization for Shizuku & MacroX if it keeps restarting."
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
        const val DEFAULT_BIND_TIMEOUT_MS = 10_000L

        private fun queryLiveStatus(context: Context): ShizukuStatusSnapshot {
            val installed = isShizukuAppInstalled(context)
            val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            val granted = if (binderAlive) {
                runCatching {
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
            } else {
                false
            }
            val uid = if (binderAlive) {
                runCatching { Shizuku.getUid() }.getOrDefault(-1)
            } else {
                -1
            }

            val detail = when {
                !installed -> "Shizuku app is not installed on this device."
                !binderAlive -> "Shizuku is installed, but its service is not running. Open Shizuku and start it first."
                !granted -> "Shizuku is running (UID $uid). Grant MacroX permission to activate Direct Mode."
                else -> "Shizuku ready (UID $uid). Tap Activate to start MacroX Direct Helper."
            }

            return ShizukuStatusSnapshot(
                isInstalled = installed,
                isBinderRunning = binderAlive,
                isPermissionGranted = granted,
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
