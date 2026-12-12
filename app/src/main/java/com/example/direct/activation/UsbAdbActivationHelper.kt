package com.example.direct.activation

import com.example.direct.DirectEngineStatus

/**
 * Provides verified, exact ADB activation commands matching MacroX's packaged
 * `com.example.direct.helper.DirectHelperMain` entry point and the Windows 10/11
 * `toolkit/windows-adb/` scripts.
 *
 * Security: Never embeds or prints a session token inside CLI arguments.
 * When launched standalone via `adb shell`, DirectHelperMain generates its own fresh
 * 256-bit CSPRNG token in memory and pushes it directly to MacroX over kernel-UID-2000 Binder.
 */
object UsbAdbActivationHelper {
    const val APP_PACKAGE = "com.aistudio.gamemacro.kqvnpx"
    const val HELPER_ENTRY_CLASS = "com.example.direct.helper.DirectHelperMain"
    const val HELPER_PROCESS_TAG = "macrox_direct_helper"

    /**
     * Exact one-line command for manual USB/Wireless ADB activation from any PC terminal.
     * Dynamically resolves `base.apk` via `pm path`, starts DirectHelperMain under UID 2000,
     * generates a fresh 256-bit CSPRNG token inside the helper, and registers automatically
     * with MacroX via DirectBinderProvider (zero CLI token exposure).
     */
    fun buildManualAdbLaunchCommand(
        port: Int = DirectEngineStatus.DEFAULT_IPC_PORT,
        channel: String = "USB_ADB"
    ): String {
        return "adb shell \"APK=\\\$(pm path $APP_PACKAGE | grep base.apk | head -n 1 | cut -d: -f2); " +
            "nohup env CLASSPATH=\\\"\\\$APK\\\" app_process /system/bin --nice-name=$HELPER_PROCESS_TAG $HELPER_ENTRY_CLASS " +
            "--daemon --bind 127.0.0.1 --port $port --channel $channel " +
            "</dev/null >/dev/null 2>&1 &\""
    }

    fun buildEntryPointCheckCommand(): String {
        return "adb shell \"APK=\\\$(pm path $APP_PACKAGE | grep base.apk | head -n 1 | cut -d: -f2); " +
            "CLASSPATH=\\\"\\\$APK\\\" app_process /system/bin $HELPER_ENTRY_CLASS --check-entrypoint\""
    }
}
