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
  MacroX-Direct-Stop.bat, MacroX-Direct-Status.bat) launch, authenticate, verify,
  and stop the Direct Helper over USB ADB or Android 11+ Wireless ADB.
- Against older MacroX v1.2 (versionCode 3):
  The dynamic entry-point probe (`--check-entrypoint`) automatically detects that
  v1.2 does not contain DirectHelperMain, exits with code 2, and reports that
  Direct Mode is NOT active. Upgrade the phone APK to MacroX v1.3+.


FILES IN THIS TOOLKIT
--------------------------------------------------------------------------------
1. MacroX-Direct-Activate.bat
   Activates the MacroX Direct Helper over USB ADB on Android 10+ (API 29+).
   Checks ADB, rejects unauthorized/offline devices, supports single or
   interactive multi-device selection, resolves the installed MacroX APK path
   dynamically via `pm path`, probes the helper entry point, generates a fresh
   256-bit CSPRNG session token, launches the helper with token passed over
   stdin (never CLI arguments), and verifies both process PID and loopback IPC
   PING before reporting success.

2. MacroX-Direct-Stop.bat
   Cleanly stops the Direct Helper by cancelling any active injected pointers,
   sending an authenticated SHUTDOWN command over loopback IPC, verifying the
   helper exited, and deleting the local session token file. Never force-stops
   the MacroX app.

3. MacroX-Direct-Status.bat
   Reports connected device, Android version/API, MacroX installation and
   version, helper entry-point availability, helper process PID, authenticated
   IPC status, and overall Direct Mode status.

4. MacroX-Direct-Wireless-Activate.bat
   Activates the same Direct Helper over Android 11+ (API 30+) Wireless
   Debugging using an already-authenticated official `adb pair` trust. Never
   logs pairing codes, ADB private keys, or session tokens.

5. README.txt
   This setup and troubleshooting guide.


PREREQUISITES (WINDOWS 10 / 11)
--------------------------------------------------------------------------------
1. Install Android SDK Platform-Tools (contains adb.exe):
   - Download official Android Platform-Tools from developer.android.com.
   - Extract to a folder such as C:\platform-tools and add it to Windows PATH
     (or install via Android Studio SDK Manager, which places adb.exe in
     %LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe — auto-detected).
2. Install your phone manufacturer's Windows USB driver (Samsung, Xiaomi,
   OnePlus, Google USB Driver, etc.) if using USB activation.
3. On your Android phone:
   - Open Settings > About phone > tap "Build number" 7 times to unlock
     Developer options.
   - Open Settings > System > Developer options:
       * Enable "USB debugging" (for USB activation).
       * On Xiaomi / MIUI / HyperOS devices, also enable
         "USB debugging (Security settings)" if Direct Playback injection is
         blocked by OEM policy.
       * For Wireless activation (Android 11+ only), enable "Wireless
         debugging" while connected to the same Wi-Fi network as your PC.


HOW TO USE — USB ADB ACTIVATION (ANDROID 10+)
--------------------------------------------------------------------------------
1. Connect your phone to your Windows 10/11 PC with a data-capable USB cable.
2. Unlock your phone and tap "Allow" on the "Allow USB debugging?" prompt.
3. Double-click `MacroX-Direct-Activate.bat` (or run it from Command Prompt).
4. If multiple phones are connected, enter the number of the target phone.
5. Wait for verification:
   - On MacroX v1.2 (current baseline): Exits cleanly with [NOT YET OPERATIONAL]
     and code 2 because DirectHelperMain is not packaged yet.
   - On Direct Mode build: Verifies helper PID + authenticated loopback PING
     and displays [SUCCESS]. You may then unplug USB.


HOW TO USE — WIRELESS ADB ACTIVATION (ANDROID 11+)
--------------------------------------------------------------------------------
1. Connect your phone and Windows PC to the SAME Wi-Fi network.
2. On your phone: Settings > Developer options > Wireless debugging (ON).
3. First-time pairing (only once per PC, using Android's official ADB flow):
   - Tap "Pair device with pairing code" on your phone.
   - Open Command Prompt on Windows and run:
       adb pair <IP_ADDRESS>:<PAIRING_PORT>
   - Enter the 6-digit pairing code when prompted by adb.
4. Run `MacroX-Direct-Wireless-Activate.bat`.
5. Enter the "IP address & Port" shown on the main Wireless debugging screen
   (note: this connect port is DIFFERENT from the temporary pairing port).
6. Once verified active, you can turn off Wireless debugging until the next
   device reboot.


HOW TO CHECK STATUS OR STOP DIRECT MODE
--------------------------------------------------------------------------------
- Check status at any time:
    Run `MacroX-Direct-Status.bat`
- Stop Direct Helper cleanly (releases any active touches, keeps MacroX open):
    Run `MacroX-Direct-Stop.bat`


REBOOT & AUTOMATIC FALLBACK BEHAVIOR
--------------------------------------------------------------------------------
- Android terminates all background shell (UID 2000) helper processes whenever
  the phone restarts.
- After a reboot, Direct Mode is inactive until you reactivate via Shizuku,
  Wireless Debugging, or USB ADB.
- MacroX automatically falls back to its standard Overlay Touch Pad (Android
  10-13) / Accessibility Motion Capture (Android 14+) and Accessibility
  playback so your saved macros and floating dock remain usable immediately.


SECURITY & PRIVACY SAFEGUARDS
--------------------------------------------------------------------------------
- Session tokens are generated with .NET Cryptographic RandomNumberGenerator
  (256-bit / 32 random bytes).
- Tokens are passed to `app_process` via standard input (--stdin-auth), NEVER
  as command-line arguments (preventing leaks via `ps` or /proc/<pid>/cmdline).
- Local session key files are stored only inside %LOCALAPPDATA%\MacroX with
  NTFS permissions restricted exclusively to the current Windows user and are
  deleted when `MacroX-Direct-Stop.bat` runs.
- Neither pairing codes, ADB private keys, nor session tokens are printed to
  the console or written to log files.


INTEGRATION CONTRACT (FOR FUTURE IMPLEMENTATION PHASE)
--------------------------------------------------------------------------------
- Package Name       : com.aistudio.gamemacro.kqvnpx
- Proposed Entry     : com.example.direct.helper.DirectHelperMain
- Proposed Process   : macrox_direct_helper
- Proposed IPC Bind  : 127.0.0.1:47821 (loopback-only)
- Entry Probe Flag   : --check-entrypoint  -> stdout: MACROX_DIRECT_HELPER_READY
- Launch Flags       : --daemon --bind 127.0.0.1 --port 47821 --stdin-auth
                       --nice-name macrox_direct_helper
- IPC Control Frames : JSON-line allowlisted commands authenticated with
                       constant-time token verification (PING, CANCEL_INJECTION,
                       SHUTDOWN, etc.). No arbitrary shell command exists.


TROUBLESHOOTING
--------------------------------------------------------------------------------
- "adb.exe not found":
  Install Android Platform Tools and add its folder to Windows PATH.
- "Device is UNAUTHORIZED":
  Unlock your phone screen, accept "Allow USB debugging", and retry.
- "Device is OFFLINE":
  Reconnect USB cable, switch USB mode to File Transfer (MTP), or run
  `adb kill-server` followed by `adb start-server`.
- "NOT YET OPERATIONAL / DirectHelperMain not found":
  Expected on MacroX v1.2. Wait until the Direct Mode MacroX APK is built and
  installed on the phone.
- "Wireless ADB connection not authorized":
  Run `adb pair <IP>:<PAIR_PORT>` once from Command Prompt first, then enter
  the main Wireless debugging connect `IP:PORT` in the wireless script.
================================================================================
