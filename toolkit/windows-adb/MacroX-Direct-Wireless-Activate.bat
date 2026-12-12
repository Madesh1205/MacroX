@echo off
setlocal EnableExtensions EnableDelayedExpansion

:: ============================================================================
:: MacroX Direct Mode - Wireless ADB Activation Script (Windows 10/11)
:: Developer: MADNA Labs
:: Target App: MacroX (com.aistudio.gamemacro.kqvnpx)
::
:: STATUS: PRE-IMPLEMENTATION BLUEPRINT (NOT YET OPERATIONAL ON MACROX v1.2)
:: Uses Android 11+ official Wireless Debugging (ADB over Wi-Fi) paired via
:: Android's standard adb pair workflow. Never logs pairing codes, private
:: keys, or session tokens.
:: ============================================================================

title MacroX Direct Mode - Wireless ADB Activator

set "APP_PACKAGE=com.aistudio.gamemacro.kqvnpx"
set "MIN_WIRELESS_SDK=30"
set "HELPER_ENTRY_CLASS=com.example.direct.helper.DirectHelperMain"
set "HELPER_PROCESS_TAG=macrox_direct_helper"
set "HELPER_IPC_PORT=47821"
set "LOCAL_FWD_PORT=47821"
set "STATE_DIR=%LOCALAPPDATA%\MacroX"

echo.
echo ============================================================================
echo   MacroX Direct Mode - Wireless ADB Activator  (Android 11+)
echo ============================================================================
echo   [NOTICE] Pre-implementation toolkit for upcoming Direct Mode release.
echo   Requires Android 11+ Wireless Debugging paired via official adb pair.
echo   Pairing codes, ADB keys, and session tokens are NEVER logged.
echo ============================================================================
echo.

:: Locate ADB
set "ADB_BIN="
for /f "delims=" %%A in ('where adb 2^>nul') do (
    if not defined ADB_BIN set "ADB_BIN=%%A"
)
if not defined ADB_BIN (
    if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" (
        set "ADB_BIN=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
    )
)
if not defined ADB_BIN (
    echo [ERROR] adb.exe not found in PATH or default Android SDK folder.
    goto :fail
)
echo [OK] ADB found: "%ADB_BIN%"
"%ADB_BIN%" start-server >nul 2>&1

:: Check for already-connected wireless ADB targets (host:port format)
set /a WIFI_COUNT=0
for /f "skip=1 tokens=1,2" %%D in ('"%ADB_BIN%" devices 2^>nul') do (
    if /i "%%E"=="device" (
        echo %%D | findstr /C:":" >nul 2>&1
        if not errorlevel 1 (
            set /a WIFI_COUNT+=1
            set "WDEV_!WIFI_COUNT!=%%D"
        )
    ) else if /i "%%E"=="unauthorized" (
        echo [WARN] Unauthorized device detected: %%D
    ) else if /i "%%E"=="offline" (
        echo [WARN] Offline device detected: %%D
    )
)

set "TARGET_SERIAL="
if !WIFI_COUNT! EQU 1 (
    echo [OK] Found active Wireless ADB connection: !WDEV_1!
    set /p "USE_EXISTING=Use !WDEV_1!? ^(Y/N^): "
    if /i "!USE_EXISTING!"=="Y" set "TARGET_SERIAL=!WDEV_1!"
) else if !WIFI_COUNT! GTR 1 (
    echo Multiple active Wireless ADB connections found:
    for /l %%I in (1,1,!WIFI_COUNT!) do (
        echo   [%%I] !WDEV_%%I!
    )
    echo   [N] Connect to a different Wireless Debugging IP:PORT
    set /p "WCHOICE=Choose option: "
    for /l %%I in (1,1,!WIFI_COUNT!) do (
        if "!WCHOICE!"=="%%I" set "TARGET_SERIAL=!WDEV_%%I!"
    )
)

if not defined TARGET_SERIAL (
    echo.
    echo On your Android 11+ phone:
    echo   1. Connect phone and PC to the SAME Wi-Fi network.
    echo   2. Open Settings ^> Developer options ^> Wireless debugging ^(ON^).
    echo   3. If this PC is not paired yet, run:  adb pair ^<IP^>:^<PAIR_PORT^>
    echo      ^(ADB will prompt securely for the 6-digit pairing code.^)
    echo   4. Read the "IP address & Port" shown on the Wireless debugging screen.
    echo.
    set /p "WIFI_ENDPOINT=Enter Wireless Debugging IP:PORT ^(e.g. 192.168.1.42:37891^): "
    if not defined WIFI_ENDPOINT (
        echo [ERROR] No IP:PORT provided.
        goto :fail
    )
    echo !WIFI_ENDPOINT! | findstr /R "^[0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*:[0-9][0-9]*$" >nul 2>&1
    if errorlevel 1 (
        echo [ERROR] Invalid IP:PORT format. Expected IPv4:PORT such as 192.168.1.42:37891.
        goto :fail
    )
    echo [INFO] Connecting to !WIFI_ENDPOINT! using existing trusted ADB pairing...
    "%ADB_BIN%" connect !WIFI_ENDPOINT! >nul 2>&1
    timeout /t 1 /nobreak >nul

    set "WSTATE="
    for /f "delims=" %%S in ('"%ADB_BIN%" -s "!WIFI_ENDPOINT!" get-state 2^>nul') do set "WSTATE=%%S"
    if /i not "!WSTATE!"=="device" (
        echo [ERROR] Wireless ADB connection is not authorized ^(state: !WSTATE!^).
        echo         Ensure this PC was paired first via: adb pair ^<IP^>:^<PAIR_PORT^>
        goto :fail
    )
    set "TARGET_SERIAL=!WIFI_ENDPOINT!"
    echo [OK] Authenticated Wireless ADB connection established: !TARGET_SERIAL!
)

:: Verify Android 11+ (API >= 30)
set "ANDROID_REL="
set "ANDROID_SDK="
for /f "delims=" %%R in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell getprop ro.build.version.release 2^>nul') do set "ANDROID_REL=%%R"
for /f "delims=" %%K in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell getprop ro.build.version.sdk 2^>nul') do set "ANDROID_SDK=%%K"

if not defined ANDROID_SDK (
    echo [ERROR] Failed to query Android SDK version over wireless ADB.
    goto :fail
)
echo [OK] Android version: Android !ANDROID_REL! ^(API !ANDROID_SDK!^)
if !ANDROID_SDK! LSS %MIN_WIRELESS_SDK% (
    echo [ERROR] Wireless Debugging requires Android 11 ^(API 30^)+. Use MacroX-Direct-Activate.bat via USB.
    goto :fail
)

:: Verify MacroX installed & resolve APK path
set "RAW_PM_PATH="
for /f "delims=" %%P in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell pm path %APP_PACKAGE% 2^>nul') do (
    echo %%P | findstr /C:"base.apk" >nul 2>&1
    if not errorlevel 1 (
        set "RAW_PM_PATH=%%P"
    ) else if not defined RAW_PM_PATH (
        set "RAW_PM_PATH=%%P"
    )
)
if not defined RAW_PM_PATH (
    echo [ERROR] MacroX ^(%APP_PACKAGE%^) is not installed on !TARGET_SERIAL!.
    goto :fail
)
set "APK_PATH=!RAW_PM_PATH:package:=!"
set "APK_PATH=!APK_PATH: =!"
echo [OK] MacroX installed: !APK_PATH!

:: Probe Direct Helper entry point
echo [INFO] Probing Direct Helper entry point ^(%HELPER_ENTRY_CLASS%^)...
set "PROBE_OUT="
for /f "delims=" %%O in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell "CLASSPATH='!APK_PATH!' app_process /system/bin %HELPER_ENTRY_CLASS% --check-entrypoint" 2^>nul') do (
    set "PROBE_OUT=%%O"
)

if /i not "!PROBE_OUT!"=="MACROX_DIRECT_HELPER_READY" (
    echo.
    echo ============================================================================
    echo   [NOT YET OPERATIONAL] Direct Mode Helper Not Found in Installed APK
    echo ============================================================================
    echo   Expected helper class : %HELPER_ENTRY_CLASS%
    echo   Probe result          : !PROBE_OUT!
    echo.
    echo   Direct Mode is NOT active.
    echo   Install the Direct Mode MacroX build before running wireless activation.
    echo ============================================================================
    exit /b 2
)

:: Generate private CSPRNG 256-bit session token (never printed or logged)
if not exist "%STATE_DIR%" mkdir "%STATE_DIR%" >nul 2>&1
icacls "%STATE_DIR%" /inheritance:r /grant:r "%USERNAME%:(OI)(CI)F" >nul 2>&1

set "SAFE_SER=!TARGET_SERIAL::=_!"
set "SAFE_SER=!SAFE_SER:.=_!"
set "TOKEN_FILE=%STATE_DIR%\session_!SAFE_SER!.key"

powershell -NoProfile -Command "$b = New-Object byte[] 32; [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); $hex = -join ($b | ForEach-Object { $_.ToString('x2') }); [System.IO.File]::WriteAllText($env:TOKEN_FILE, $hex, [System.Text.Encoding]::ASCII)" >nul 2>&1
if errorlevel 1 (
    echo [ERROR] Failed to generate cryptographic session token.
    goto :fail
)
icacls "%TOKEN_FILE%" /inheritance:r /grant:r "%USERNAME%:F" >nul 2>&1

:: Launch Direct Helper via stdin-auth (no token in command line)
echo [INFO] Launching Direct Helper daemon over Wireless ADB...
type "%TOKEN_FILE%" | "%ADB_BIN%" -s "!TARGET_SERIAL!" shell "IFS= read -r _tok; (printf '%%s\n' \"$_tok\" | nohup env CLASSPATH='!APK_PATH!' app_process /system/bin %HELPER_ENTRY_CLASS% --daemon --bind 127.0.0.1 --port %HELPER_IPC_PORT% --stdin-auth --nice-name %HELPER_PROCESS_TAG% >/dev/null 2>&1 &); unset _tok" >nul 2>&1
timeout /t 2 /nobreak >nul

:: Verify process + authenticated loopback IPC PING
set "HELPER_PID="
for /f "tokens=2" %%P in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell ps -A 2^>nul ^| findstr /C:"%HELPER_PROCESS_TAG%"') do (
    if not defined HELPER_PID set "HELPER_PID=%%P"
)
if not defined HELPER_PID (
    echo [ERROR] Direct Helper process did not start. Direct Mode is NOT active.
    del /f /q "%TOKEN_FILE%" >nul 2>&1
    goto :fail
)

"%ADB_BIN%" -s "!TARGET_SERIAL!" forward tcp:%LOCAL_FWD_PORT% tcp:%HELPER_IPC_PORT% >nul 2>&1
set "IPC_VERIFIED=0"
powershell -NoProfile -Command ^
  "$tok = [System.IO.File]::ReadAllText($env:TOKEN_FILE).Trim();" ^
  "$c = New-Object System.Net.Sockets.TcpClient('127.0.0.1', %LOCAL_FWD_PORT%);" ^
  "$c.ReceiveTimeout = 3000; $c.SendTimeout = 3000;" ^
  "$s = $c.GetStream();" ^
  "$w = New-Object System.IO.StreamWriter($s); $w.AutoFlush = $true;" ^
  "$r = New-Object System.IO.StreamReader($s);" ^
  "$w.WriteLine(('{\"cmd\":\"PING\",\"token\":\"' + $tok + '\"}'));" ^
  "$resp = $r.ReadLine();" ^
  "$c.Close();" ^
  "if ($resp -and $resp.Contains('\"status\":\"OK\"')) { exit 0 } else { exit 1 }" >nul 2>&1
if not errorlevel 1 set "IPC_VERIFIED=1"
"%ADB_BIN%" -s "!TARGET_SERIAL!" forward --remove tcp:%LOCAL_FWD_PORT% >nul 2>&1

if "!IPC_VERIFIED!" NEQ "1" (
    echo [ERROR] Direct Helper IPC verification failed. Direct Mode is NOT verified active.
    goto :fail
)

echo.
echo ============================================================================
echo   [SUCCESS] MacroX Direct Helper is RUNNING and IPC-VERIFIED over Wi-Fi!
echo   Device : !TARGET_SERIAL! ^(Android !ANDROID_REL!, API !ANDROID_SDK!^)
echo   PID    : !HELPER_PID!
echo   Note   : You may now disable Wireless Debugging. Re-activate after reboot.
echo ============================================================================
exit /b 0

:fail
echo.
echo [FAILED] Wireless Direct Mode activation did NOT succeed.
exit /b 1
