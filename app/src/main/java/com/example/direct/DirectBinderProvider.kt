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
        val callingUid = enforceAuthorizedCaller()

        if (method != METHOD_REGISTER_SESSION || extras == null) {
            return Bundle().apply { putBoolean("accepted", false) }
        }

        val port = extras.getInt("port", -1)
        val token = extras.getString("token")
        if (port !in 1024..65535 || !DirectIpcProtocol.isValidTokenFormat(token)) {
            return Bundle().apply { putBoolean("accepted", false) }
        }

        val rawPid = extras.getInt("pid", -1)
        val callingPid = Binder.getCallingPid()
        val verifiedPid = validateAndResolvePid(
            claimedPid = rawPid,
            callingPid = callingPid,
            callingUid = callingUid,
            ownUid = Process.myUid()
        ) ?: return Bundle().apply { putBoolean("accepted", false) }

        val bootId = extras.getString("bootId").orEmpty()
        if (!isValidBootId(bootId)) {
            return Bundle().apply { putBoolean("accepted", false) }
        }

        val channel = parseAllowedHelperChannel(extras.getString("channel"))
            ?: return Bundle().apply { putBoolean("accepted", false) }

        // Always record the kernel-verified Binder calling UID rather than trusting a bundle integer.
        DirectSessionRegistry.register(
            RegisteredDirectSession(
                port = port,
                token = token!!,
                pid = verifiedPid,
                uid = callingUid,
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
    ): Cursor? {
        enforceAuthorizedCaller()
        return null
    }

    override fun getType(uri: Uri): String? {
        enforceAuthorizedCaller()
        return null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        enforceAuthorizedCaller()
        return null
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        enforceAuthorizedCaller()
        return 0
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        enforceAuthorizedCaller()
        return 0
    }

    private fun enforceAuthorizedCaller(): Int {
        val callingUid = Binder.getCallingUid()
        if (!isAuthorizedCallerUid(callingUid, Process.myUid())) {
            throw SecurityException("Unauthorized caller UID=$callingUid for MacroX DirectBinderProvider.")
        }
        return callingUid
    }

    companion object {
        const val METHOD_REGISTER_SESSION = "REGISTER_SESSION"
        const val SHELL_UID = 2000
        const val ROOT_UID = 0
        const val MAX_BOOT_ID_LENGTH = 128

        internal fun isAuthorizedCallerUid(callingUid: Int, ownUid: Int): Boolean {
            return callingUid == SHELL_UID || callingUid == ROOT_UID || callingUid == ownUid
        }

        internal fun validateAndResolvePid(
            claimedPid: Int,
            callingPid: Int,
            callingUid: Int,
            ownUid: Int
        ): Int? {
            if (callingUid != ownUid && callingPid > 0) {
                if (claimedPid > 0 && claimedPid != callingPid) {
                    return null
                }
                return callingPid
            }
            return if (claimedPid >= -1) claimedPid else null
        }

        internal fun isValidBootId(bootId: String): Boolean {
            if (bootId.length > MAX_BOOT_ID_LENGTH) return false
            return bootId.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' || it == '-' || it == '_' || it == '.' }
        }

        internal fun parseAllowedHelperChannel(raw: String?): DirectActivationChannel? {
            if (raw.isNullOrBlank()) return DirectActivationChannel.USB_ADB
            val parsed = runCatching { DirectActivationChannel.valueOf(raw.trim()) }.getOrNull() ?: return null
            return if (parsed == DirectActivationChannel.NONE) null else parsed
        }
    }
}
