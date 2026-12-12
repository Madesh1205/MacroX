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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

data class ShizukuStatusSnapshot(
    val isInstalled: Boolean = false,
    val isBinderRunning: Boolean = false,
    val isPermissionGranted: Boolean = false,
    val shizukuUid: Int = -1,
    val statusDetail: String = "Checking Shizuku status..."
) {
    val isReadyToActivate: Boolean
        get() = isInstalled && isBinderRunning && isPermissionGranted
}

/**
 * Manages official Shizuku detection, permission request, and `Shizuku.bindUserService()`
 * lifecycle to launch MacroX's shared Direct Helper in UID 2000 (shell) or UID 0 (root).
 */
class ShizukuActivationManager(
    private val context: Context,
    private val directEngine: DirectEngine
) {
    private val _shizukuStatus = MutableStateFlow(ShizukuStatusSnapshot())
    val shizukuStatus: StateFlow<ShizukuStatusSnapshot> = _shizukuStatus.asStateFlow()

    @Volatile
    private var boundServiceBinder: IBinder? = null

    @Volatile
    private var activeServiceArgs: Shizuku.UserServiceArgs? = null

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
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        }
        refreshStatus()
    }

    fun close() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionListener)
        }
        unbindUserService(destroy = false)
    }

    fun refreshStatus(): ShizukuStatusSnapshot {
        val installed = isShizukuAppInstalled()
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

        val snapshot = ShizukuStatusSnapshot(
            isInstalled = installed,
            isBinderRunning = binderAlive,
            isPermissionGranted = granted,
            shizukuUid = uid,
            statusDetail = detail
        )
        _shizukuStatus.value = snapshot
        return snapshot
    }

    fun requestPermission(): Boolean {
        val status = refreshStatus()
        if (!status.isBinderRunning) return false
        if (status.isPermissionGranted) return true
        return runCatching {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    fun openShizukuApp(): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return false
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    suspend fun activateDirectHelper(): DirectConnectResult {
        val status = refreshStatus()
        if (!status.isInstalled) {
            return DirectConnectResult.Failed("Shizuku is not installed.")
        }
        if (!status.isBinderRunning) {
            return DirectConnectResult.Failed("Shizuku service is not running. Start Shizuku first.")
        }
        if (!status.isPermissionGranted) {
            requestPermission()
            return DirectConnectResult.Failed("Grant Shizuku permission when prompted, then tap Activate again.")
        }

        val token = DirectIpcProtocol.generateSessionToken()
        val binderDeferred = CompletableDeferred<IBinder?>()
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuDirectUserService::class.java.name)
        )
            .daemon(true)
            .processNameSuffix("direct_helper")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                boundServiceBinder = service
                if (!binderDeferred.isCompleted) binderDeferred.complete(service)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                boundServiceBinder = null
                if (!binderDeferred.isCompleted) binderDeferred.complete(null)
            }
        }

        activeServiceArgs = args
        activeConnection = conn

        try {
            Shizuku.bindUserService(args, conn)
        } catch (e: Throwable) {
            return DirectConnectResult.Failed("Shizuku bindUserService failed: ${e.message}")
        }

        val binder = withTimeoutOrNull(8_000L) { binderDeferred.await() }
            ?: return DirectConnectResult.Failed("Timed out waiting for Shizuku UserService to start.")

        val startOutcome = invokeStartHelperTransaction(
            binder = binder,
            port = DirectEngineStatus.DEFAULT_IPC_PORT,
            token = token
        )
        if (startOutcome.first <= 0) {
            return DirectConnectResult.Failed(startOutcome.second)
        }

        return directEngine.connect(
            port = startOutcome.first,
            token = token,
            channel = DirectActivationChannel.SHIZUKU
        )
    }

    fun unbindUserService(destroy: Boolean = true) {
        val binder = boundServiceBinder
        if (destroy && binder != null) {
            runCatching {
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
        val args = activeServiceArgs
        val conn = activeConnection
        if (args != null && conn != null) {
            runCatching { Shizuku.unbindUserService(args, conn, destroy) }
        }
        boundServiceBinder = null
        activeServiceArgs = null
        activeConnection = null
    }

    private fun invokeStartHelperTransaction(
        binder: IBinder,
        port: Int,
        token: String
    ): Pair<Int, String> {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuDirectUserService.INTERFACE_DESCRIPTOR)
            data.writeInt(port)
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

    private fun isShizukuAppInstalled(): Boolean {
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

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 47821
    }
}
