package com.example.direct

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.example.direct.protocol.DirectIpcProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RegisteredDirectSession(
    val port: Int,
    val token: String,
    val pid: Int,
    val uid: Int,
    val bootId: String,
    val channel: DirectActivationChannel,
    val registeredAtMs: Long = System.currentTimeMillis()
)

/**
 * In-memory registry of the latest verified Direct Helper session handed off over Binder
 * or launched via Shizuku. Session tokens stay strictly in RAM (never logged or persisted).
 */
object DirectSessionRegistry {
    private val _latestSession = MutableStateFlow<RegisteredDirectSession?>(null)
    val latestSession: StateFlow<RegisteredDirectSession?> = _latestSession.asStateFlow()

    fun register(session: RegisteredDirectSession) {
        _latestSession.value = session
    }

    fun clear() {
        _latestSession.value = null
    }
}

/**
 * Kernel-UID-gated ContentProvider used exclusively by MacroX's own UID 2000 (shell) or
 * UID 0 (root) Direct Helper to hand off its freshly generated loopback session credentials
 * without exposing tokens on command lines, logcat, or world-readable files.
 */
class DirectBinderProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val callingUid = Binder.getCallingUid()
        if (!isAuthorizedCallerUid(callingUid, Process.myUid())) {
            throw SecurityException("Unauthorized caller UID=$callingUid for MacroX DirectBinderProvider.")
        }

        if (method != METHOD_REGISTER_SESSION || extras == null) {
            return Bundle().apply { putBoolean("accepted", false) }
        }

        val port = extras.getInt("port", DirectEngineStatus.DEFAULT_IPC_PORT)
        val token = extras.getString("token")
        if (port !in 1024..65535 || !DirectIpcProtocol.isValidTokenFormat(token)) {
            return Bundle().apply { putBoolean("accepted", false) }
        }

        val pid = extras.getInt("pid", -1)
        // Security (M4): Always record the kernel-verified Binder calling UID rather than
        // trusting a client-supplied bundle integer.
        val uid = callingUid
        val bootId = extras.getString("bootId").orEmpty()
        val channel = extras.getString("channel")?.let { raw ->
            runCatching { DirectActivationChannel.valueOf(raw) }.getOrNull()
        } ?: DirectActivationChannel.USB_ADB

        DirectSessionRegistry.register(
            RegisteredDirectSession(
                port = port,
                token = token!!,
                pid = pid,
                uid = uid,
                bootId = bootId,
                channel = channel
            )
        )

        return Bundle().apply { putBoolean("accepted", true) }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val METHOD_REGISTER_SESSION = "REGISTER_SESSION"
        const val SHELL_UID = 2000
        const val ROOT_UID = 0

        internal fun isAuthorizedCallerUid(callingUid: Int, ownUid: Int): Boolean {
            return callingUid == SHELL_UID || callingUid == ROOT_UID || callingUid == ownUid
        }
    }
}
