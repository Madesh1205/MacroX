================================================================================
MacroX Direct Mode — Windows 10/11 ADB Activation Toolkit
Developer: MADNA Labs
Target Package: com.aistudio.gamemacro.kqvnpx
Supported App Release: MacroX v1.3+ (versionCode 4+)
================================================================================

STATUS NOTICE
--------------------------------------------------------------------------------
STATUS: OPERATIONAL ON MACROX v1.3+ (versionCode 4+)

MacroX v1.3 packages the Direct Helper entry point
(com.example.direct.helper.DirectHelperMain) directly inside the installed APK.

- Against MacroX v1.3+ (versionCode 4+):
  All four scripts (MacroX-Direct-Activate.bat, MacroX-Direct-Wireless-Activate.bat,
  MacroX-Direct-Stop.bat, MacroX-Direct-Status.bat) launch, authenticate, verify
  both loopback IPC PING and MacroX Binder registration, and stop the helper
  cleanly over USB ADB or Android 11+ Wireless ADB.
- Against older MacroX v1.2 (versionCode 3):
  Both the `versionCode >= 4` check and `--check-entrypoint` probe detect older
  builds cleanly, exit with code 2, and never claim Direct Mode is active.


FILES IN THIS TOOLKIT
--------------------------------------------------------------------------------
1. MacroX-Direct-Activate.bat
   Activates MacroX Direct Helper over USB ADB on Android 10+ (API 29+).
   - Detects ADB, rejects unauthorized/offline devices, supports multi-device selection.
   - Verifies Android API >= 29, MacroX versionCode >= 4, and `--check-entrypoint`.
   - Idempotent re-activation: preserves an already-verified running helper without
     overwriting its key; stops stale helpers cleanly before launching fresh.
   - Stages a 256-bit CSPRNG token privately into a `.tmp` file, passes it via stdin
     (`--stdin-auth`), uses native `app_process --nice-name=macrox_direct_helper`,
     forwards a dynamic PC port (`adb forward tcp:0 tcp:47821`), and verifies BOTH
     authenticated `PING` and `macroxRegistered == true` before promoting the key
     and reporting `[SUCCESS]`.

2. MacroX-Direct-Stop.bat
   Cleanly stops the Direct Helper by sending `CANCEL_INJECTION` + `SHUTDOWN` over
   a dynamic loopback forward, verifying process exit, and deleting the local key.
   Never force-stops the MacroX app.

3. MacroX-Direct-Status.bat
   Reports connected device, Android version/API, MacroX version & versionCode,
   helper entry-point availability, helper PID, authenticated IPC status, MacroX
   Binder registration state, and overall Direct Mode status.

4. MacroX-Direct-Wireless-Activate.bat
   Activates the same Direct Helper over Android 11+ (API 30+) Wireless Debugging
   with `--channel WIRELESS_ADB`, strict IPv4/port validation, idempotent re-run
   protection, and verified Binder registration.

5. README.txt
   This setup and troubleshooting guide.


PREREQUISITES (WINDOWS 10 / 11)
--------------------------------------------------------------------------------
1. Install Android SDK Platform-Tools (contains adb.exe):
   - Download official Android Platform-Tools from developer.android.com.
   - Extract to a folder such as C:\platform-tools and add it to Windows PATH
     (or install via Android Studio SDK Manager:
     %LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe — auto-detected).
2. Install your phone manufacturer's Windows USB driver (Samsung, Xiaomi,
   OnePlus, Google USB Driver, etc.) if using USB activation.
3. On your Android phone:
   - Open MacroX v1.3+ at least once (keep it open during PC activation so
     Binder registration completes immediately).
   - Enable Developer options > USB debugging (for USB activation).
   - On Xiaomi / MIUI / HyperOS / ColorOS devices, also enable
     "USB debugging (Security settings)" if Direct Playback injection is
     blocked by OEM policy.
   - For Wireless activation (Android 11+ only), enable "Wireless debugging"
     while connected to the same Wi-Fi network as your PC.


HOW TO USE — USB ADB ACTIVATION (ANDROID 10+)
--------------------------------------------------------------------------------
1. Connect your phone to your Windows 10/11 PC with a data-capable USB cable.
2. Unlock your phone, open MacroX, and accept "Allow USB debugging?".
3. Run `MacroX-Direct-Activate.bat`.
4. Wait for `[SUCCESS] MacroX Direct Helper is RUNNING, IPC-VERIFIED, and REGISTERED!`.
5. You may now unplug USB. Re-activation is required after a phone reboot.


HOW TO USE — WIRELESS ADB ACTIVATION (ANDROID 11+)
--------------------------------------------------------------------------------
1. Connect your phone and Windows PC to the SAME Wi-Fi network.
2. On your phone: Settings > Developer options > Wireless debugging (ON).
3. First-time pairing (only once per PC):
   - Tap "Pair device with pairing code" on your phone.
   - Run: `adb pair <IP_ADDRESS>:<PAIRING_PORT>` and enter the 6-digit code.
4. Keep MacroX open on your phone and run `MacroX-Direct-Wireless-Activate.bat`.
5. Enter the "IP address & Port" shown on the main Wireless debugging screen
   (different from the temporary pairing port).
6. Once verified registered, you may turn off Wireless debugging until reboot.


SECURITY & PRIVACY SAFEGUARDS
--------------------------------------------------------------------------------
- Session tokens are 256-bit (32 random bytes) generated by .NET CSPRNG and passed
  via standard input (`--stdin-auth`), NEVER in CLI arguments.
- Empty or malformed `--stdin-auth` tokens cause the helper to exit immediately
  (code 2) rather than running with an unknown token.
- Local session keys are stored only inside `%LOCALAPPDATA%\MacroX` with NTFS
  permissions restricted to the current Windows user, staged atomically, and
  deleted by `MacroX-Direct-Stop.bat`.
- Neither pairing codes, ADB private keys, nor session tokens are printed or logged.


LAUNCH CONTRACT
--------------------------------------------------------------------------------
- Package Name       : com.aistudio.gamemacro.kqvnpx (versionCode >= 4)
- Helper Entry Class : com.example.direct.helper.DirectHelperMain
- Native Process Tag : --nice-name=macrox_direct_helper (before class name)
- Loopback IPC Bind  : 127.0.0.1:47821 (SO_REUSEADDR, loopback-only)
- Local PC Forward   : `adb forward tcp:0 tcp:47821` (dynamic ephemeral PC port)
- Entry Probe Flag   : --check-entrypoint -> stdout: MACROX_DIRECT_HELPER_READY
- Launch Flags       : --daemon --bind 127.0.0.1 --port 47821 --stdin-auth
                       --channel USB_ADB|WIRELESS_ADB
================================================================================
