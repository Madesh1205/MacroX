# MacroX ProGuard / R8 Keep Rules (M7)
# Ensures release builds with isMinifyEnabled = true preserve entry points loaded
# dynamically by `app_process`, Shizuku `bindUserService`, Android Binder, and Room.

# 1. Direct Mode CLI Helper invoked externally by `app_process` (USB ADB / Wireless ADB)
-keep class com.example.direct.helper.DirectHelperMain {
    public static void main(java.lang.String[]);
    public static final java.lang.String ENTRYPOINT_READY_MARKER;
}

# 2. Direct Mode Shizuku UserService instantiated by reflection inside Shizuku process
-keep class com.example.direct.activation.ShizukuDirectUserService {
    public <init>();
    public <init>(android.content.Context);
    *;
}

# 3. Kernel-UID Binder ContentProvider declared in AndroidManifest.xml
-keep class com.example.direct.DirectBinderProvider {
    public <init>();
    public android.os.Bundle call(java.lang.String, java.lang.String, android.os.Bundle);
}

# 4. Direct Mode IPC & capture classes used across app_process / Shizuku process boundaries
-keep class com.example.direct.helper.DirectHelperServer { *; }
-keep class com.example.direct.helper.DirectTouchInjector { *; }
-keep class com.example.direct.helper.AndroidInputManagerSink { *; }
-keep class com.example.direct.helper.GetEventTouchStreamSource { *; }
-keep class com.example.direct.capture.ProtocolBParser { *; }
-keep class com.example.direct.capture.TouchscreenDeviceProber { *; }
-keep class com.example.direct.protocol.DirectIpcProtocol { *; }
-keep enum com.example.direct.protocol.DirectIpcCommand { *; }
-keep enum com.example.direct.DirectActivationChannel { *; }

# 5. Shizuku API & AIDL classes
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-keep class moe.shizuku.server.** { *; }
-dontwarn moe.shizuku.server.**

# 6. In-App Update WorkManager Worker & Manifest models
-keep class com.example.update.ApkDownloadWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.example.update.UpdateManifest { *; }

# Preserve source file & line numbers for crash diagnostics
-keepattributes SourceFile,LineNumberTable
