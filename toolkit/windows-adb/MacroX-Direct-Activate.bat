@echo off
setlocal EnableExtensions EnableDelayedExpansion

:: ============================================================================
:: MacroX Direct Mode - USB ADB Activation Script (Windows 10/11)
:: Developer: MADNA Labs
:: Target App: MacroX (com.aistudio.gamemacro.kqvnpx)
::
:: STATUS: PRE-IMPLEMENTATION BLUEPRINT (NOT YET OPERATIONAL ON MACROX v1.2)
:: This script defines the verified ADB preflight, device selection, dynamic
:: APK resolution, entry-point probe, and stdin-authenticated launch contract.
:: It will refuse to claim Direct Mode is active until DirectHelperMain is
:: implemented and packaged inside the MacroX APK and passes live IPC PING.
:: ============================================================================

title MacroX Direct Mode - USB ADB Activator

set "APP_PACKAGE=com.aistudio.gamemacro.kqvnpx"
set "MIN_ANDROID_SDK=29"
set "HELPER_ENTRY_CLASS=com.example.direct.helper.DirectHelperMain"
set "HELPER_PROCESS_TAG=macrox_direct_helper"
set "HELPER_IPC_PORT=47821"
set "LOCAL_FWD_PORT=47821"
set "STATE_DIR=%LOCALAPPDATA%\MacroX"

echo.
echo ============================================================================
echo   MacroX Direct Mode - USB ADB Activator  (MADNA Labs)
echo ============================================================================
echo   [NOTICE] Pre-implementation toolkit for upcoming Direct Mode release.
echo   This script verifies the installed MacroX APK before launching anything
echo   and will NEVER claim Direct Mode is active without live IPC verification.
echo ============================================================================
echo.

:: ----------------------------------------------------------------------------
:: Step 1: Locate ADB
:: ----------------------------------------------------------------------------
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
    echo [ERROR] Android Platform Tools ^(adb.exe^) not found in PATH or default SDK folder.
    echo         Install Android Platform Tools and add platform-tools to PATH.
    echo         See README.txt for setup instructions.
    goto :fail
)
echo [OK] ADB found: "%ADB_BIN%"

"%ADB_BIN%" start-server >nul 2>&1

:: ----------------------------------------------------------------------------
:: Step 2: Enumerate devices and reject unauthorized/offline states
:: ----------------------------------------------------------------------------
set /a AUTH_COUNT=0
set /a UNAUTH_COUNT=0
set /a OFFLINE_COUNT=0

for /f "skip=1 tokens=1,2" %%D in ('"%ADB_BIN%" devices 2^>nul') do (
    if not "%%D"=="" (
        if /i "%%E"=="device" (
            set /a AUTH_COUNT+=1
            set "DEV_!AUTH_COUNT!=%%D"
        ) else if /i "%%E"=="unauthorized" (
            set /a UNAUTH_COUNT+=1
            echo [WARN] Unauthorized device detected: %%D
        ) else if /i "%%E"=="offline" (
            set /a OFFLINE_COUNT+=1
            echo [WARN] Offline device detected: %%D
        ) else (
            echo [WARN] Ignored device in state [%%E]: %%D
        )
    )
)

if !AUTH_COUNT! EQU 0 (
    echo.
    if !UNAUTH_COUNT! GTR 0 (
        echo [ERROR] Device is UNAUTHORIZED. Unlock your phone and tap "Allow USB debugging".
    ) else if !OFFLINE_COUNT! GTR 0 (
        echo [ERROR] Device is OFFLINE. Unplug and reconnect the USB cable, then retry.
    ) else (
        echo [ERROR] No authorized Android device detected over ADB.
        echo         Enable Developer Options and USB Debugging, then connect via USB.
    )
    goto :fail
)

if !AUTH_COUNT! EQU 1 (
    set "TARGET_SERIAL=!DEV_1!"
    echo [OK] Authorized device selected: !TARGET_SERIAL!
) else (
    echo.
    echo Multiple authorized devices detected. Select one device:
    for /l %%I in (1,1,!AUTH_COUNT!) do (
        set "CUR_SER=!DEV_%%I!"
        set "CUR_MODEL=Unknown"
        for /f "delims=" %%M in ('"%ADB_BIN%" -s "!CUR_SER!" shell getprop ro.product.model 2^>nul') do set "CUR_MODEL=%%M"
        echo   [%%I] !CUR_SER!  ^(!CUR_MODEL!^)
    )
    echo.
    set /p "CHOICE=Enter device number ^(1-!AUTH_COUNT!^): "
    set "TARGET_SERIAL="
    for /l %%I in (1,1,!AUTH_COUNT!) do (
        if "!CHOICE!"=="%%I" set "TARGET_SERIAL=!DEV_%%I!"
    )
    if not defined TARGET_SERIAL (
        echo [ERROR] Invalid selection. Activation aborted.
        goto :fail
    )
    echo [OK] Selected device: !TARGET_SERIAL!
)

:: Re-verify selected device is still authorized and online
set "STATE_CHECK="
for /f "delims=" %%S in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" get-state 2^>nul') do set "STATE_CHECK=%%S"
if /i not "!STATE_CHECK!"=="device" (
    echo [ERROR] Selected device !TARGET_SERIAL! is not ready ^(state: !STATE_CHECK!^).
    goto :fail
)

:: ----------------------------------------------------------------------------
:: Step 3: Verify Android version (API >= 29 / Android 10+)
:: ----------------------------------------------------------------------------
set "ANDROID_REL="
set "ANDROID_SDK="
for /f "delims=" %%R in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell getprop ro.build.version.release 2^>nul') do set "ANDROID_REL=%%R"
for /f "delims=" %%K in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell getprop ro.build.version.sdk 2^>nul') do set "ANDROID_SDK=%%K"

if not defined ANDROID_SDK (
    echo [ERROR] Could not read Android SDK level from device.
    goto :fail
)
echo [OK] Android version: Android !ANDROID_REL! ^(API !ANDROID_SDK!^)

if !ANDROID_SDK! LSS %MIN_ANDROID_SDK% (
    echo [ERROR] MacroX requires Android 10 ^(API 29^) or higher. Device is API !ANDROID_SDK!.
    goto :fail
)

:: ----------------------------------------------------------------------------
:: Step 4: Verify MacroX installation and resolve live APK path dynamically
:: ----------------------------------------------------------------------------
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
    echo [ERROR] MacroX ^(%APP_PACKAGE%^) is NOT installed on !TARGET_SERIAL!.
    echo         Install MacroX first and retry.
    goto :fail
)

set "APK_PATH=!RAW_PM_PATH:package:=!"
set "APK_PATH=!APK_PATH: =!"
if not defined APK_PATH (
    echo [ERROR] Failed to parse MacroX APK path from: !RAW_PM_PATH!
    goto :fail
)
echo [OK] MacroX installed: !APK_PATH!

set "APP_VER_NAME=Unknown"
for /f "tokens=2 delims==" %%V in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell dumpsys package %APP_PACKAGE% 2^>nul ^| findstr /C:"versionName="') do (
    if "!APP_VER_NAME!"=="Unknown" set "APP_VER_NAME=%%V"
)
echo [OK] MacroX versionName: !APP_VER_NAME!

:: ----------------------------------------------------------------------------
:: Step 5: Probe Direct Helper entry point inside installed MacroX APK
::         (Never assume helper exists before implementation & packaging)
:: ----------------------------------------------------------------------------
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
    echo   Installed MacroX version : !APP_VER_NAME!
    echo   Expected helper class    : %HELPER_ENTRY_CLASS%
    echo   Probe result             : !PROBE_OUT!
    echo.
    echo   Direct Mode is NOT active.
    echo   MacroX v1.2 does not package DirectHelperMain yet. Implement and install
    echo   the Direct Mode MacroX build before running activation.
    echo ============================================================================
    exit /b 2
)
echo [OK] Direct Helper entry point verified inside installed APK.

:: ----------------------------------------------------------------------------
:: Step 6: Generate fresh 256-bit CSPRNG session token (never printed/logged)
::         Store privately for current Windows user only (for Status/Stop).
:: ----------------------------------------------------------------------------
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

:: ----------------------------------------------------------------------------
:: Step 7: Launch Direct Helper via app_process with token passed via STDIN
::         (Never passed in CLI arguments so ps / cmdline cannot leak token)
:: ----------------------------------------------------------------------------
echo [INFO] Launching Direct Helper daemon under ADB shell ^(UID 2000^)...
type "%TOKEN_FILE%" | "%ADB_BIN%" -s "!TARGET_SERIAL!" shell "IFS= read -r _tok; (printf '%%s\n' \"$_tok\" | nohup env CLASSPATH='!APK_PATH!' app_process /system/bin %HELPER_ENTRY_CLASS% --daemon --bind 127.0.0.1 --port %HELPER_IPC_PORT% --stdin-auth --nice-name %HELPER_PROCESS_TAG% >/dev/null 2>&1 &); unset _tok" >nul 2>&1

:: Brief wait for daemon bind before verification
timeout /t 2 /nobreak >nul

:: ----------------------------------------------------------------------------
:: Step 8: Verify helper process AND authenticated loopback IPC PING
:: ----------------------------------------------------------------------------
set "HELPER_PID="
for /f "tokens=2" %%P in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell ps -A 2^>nul ^| findstr /C:"%HELPER_PROCESS_TAG%"') do (
    if not defined HELPER_PID set "HELPER_PID=%%P"
)
if not defined HELPER_PID (
    echo [ERROR] Direct Helper process was not detected after launch.
    echo         Direct Mode is NOT active.
    del /f /q "%TOKEN_FILE%" >nul 2>&1
    goto :fail
)
echo [OK] Direct Helper process running ^(PID !HELPER_PID!^).

"%ADB_BIN%" -s "!TARGET_SERIAL!" forward tcp:%LOCAL_FWD_PORT% tcp:%HELPER_IPC_PORT% >nul 2>&1
if errorlevel 1 (
    echo [ERROR] Failed to create local ADB port forward for IPC verification.
    goto :fail
)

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
    echo [ERROR] Direct Helper process started, but authenticated IPC PING failed.
    echo         Direct Mode is NOT verified active.
    goto :fail
)

echo.
echo ============================================================================
echo   [SUCCESS] MacroX Direct Helper is RUNNING and IPC-VERIFIED!
echo   Device : !TARGET_SERIAL! ^(Android !ANDROID_REL!, API !ANDROID_SDK!^)
echo   PID    : !HELPER_PID!
echo   Note   : Session token was NOT printed or logged.
echo            You may now unplug USB. Re-activation is required after reboot.
echo ============================================================================
exit /b 0

:fail
echo.
echo [FAILED] MacroX Direct Mode activation did NOT succeed.
exit /b 1
