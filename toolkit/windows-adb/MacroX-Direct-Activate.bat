@echo off
setlocal EnableExtensions EnableDelayedExpansion

:: ============================================================================
:: MacroX Direct Mode - USB ADB Activation Script (Windows 10/11)
:: Developer: MADNA Labs
:: Target App: MacroX (com.aistudio.gamemacro.kqvnpx) v1.3+ (versionCode >= 4)
::
:: Guarantees (C3, C4, M1, M5, L1, L2):
:: - Idempotent re-activation: verifies an already-running helper without
::   clobbering its working token; cleanly stops stale helpers before relaunch.
:: - Atomic token staging: never overwrites a working token before confirming
::   BOTH live loopback IPC PING and MacroX Binder registration.
:: - Uses native `app_process --nice-name=macrox_direct_helper` before class name
::   and dynamic PC forwarding (`adb forward tcp:0 tcp:47821`).
:: - Never prints or logs session tokens; never claims SUCCESS if verification fails.
:: ============================================================================

title MacroX Direct Mode - USB ADB Activator

set "APP_PACKAGE=com.aistudio.gamemacro.kqvnpx"
set "MIN_ANDROID_SDK=29"
set "MIN_APP_VERSION_CODE=4"
set "HELPER_ENTRY_CLASS=com.example.direct.helper.DirectHelperMain"
set "HELPER_PROCESS_TAG=macrox_direct_helper"
set "HELPER_IPC_PORT=47821"
set "HELPER_CHANNEL=USB_ADB"
set "STATE_DIR=%LOCALAPPDATA%\MacroX"

echo.
echo ============================================================================
echo   MacroX Direct Mode - USB ADB Activator  (MADNA Labs - v1.3+)
echo ============================================================================
echo   Verifies ADB, installed MacroX APK, helper PID, loopback IPC PING, and
echo   MacroX Binder session registration before reporting success.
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
:: Step 4: Verify MacroX installation, versionCode >= 4, and resolve base.apk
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
    echo         Install MacroX v1.3+ first and retry.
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
set "APP_VER_CODE=0"
for /f "tokens=2 delims==" %%V in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell dumpsys package %APP_PACKAGE% 2^>nul ^| findstr /C:"versionName="') do (
    if "!APP_VER_NAME!"=="Unknown" set "APP_VER_NAME=%%V"
)
for /f "tokens=1" %%C in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell dumpsys package %APP_PACKAGE% 2^>nul ^| findstr /C:"versionCode="') do (
    if "!APP_VER_CODE!"=="0" (
        set "RAW_VC=%%C"
        set "APP_VER_CODE=!RAW_VC:versionCode=!"
        set "APP_VER_CODE=!APP_VER_CODE:~1!"
    )
)
echo [OK] MacroX version: v!APP_VER_NAME! ^(versionCode !APP_VER_CODE!^)

if !APP_VER_CODE! LSS %MIN_APP_VERSION_CODE% (
    echo [ERROR] Installed MacroX ^(versionCode !APP_VER_CODE!^) does not support Direct Mode.
    echo         Upgrade to MacroX v1.3+ ^(versionCode %MIN_APP_VERSION_CODE%+^) and retry.
    exit /b 2
)

:: ----------------------------------------------------------------------------
:: Step 5: Probe Direct Helper entry point inside installed MacroX APK
:: ----------------------------------------------------------------------------
echo [INFO] Probing Direct Helper entry point ^(%HELPER_ENTRY_CLASS%^)...
set "PROBE_OUT="
for /f "delims=" %%O in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell "CLASSPATH='!APK_PATH!' app_process /system/bin %HELPER_ENTRY_CLASS% --check-entrypoint" 2^>nul') do (
    set "PROBE_OUT=%%O"
)

if /i not "!PROBE_OUT!"=="MACROX_DIRECT_HELPER_READY" (
    echo [ERROR] Direct Helper entry point check failed ^(result: !PROBE_OUT!^).
    echo         Ensure MacroX v1.3+ APK is installed and not corrupted.
    exit /b 2
)
echo [OK] Direct Helper entry point verified inside installed APK.

:: ----------------------------------------------------------------------------
:: Step 6: Prepare user-private state dir & check for already-running helper (C4)
:: ----------------------------------------------------------------------------
if not exist "%STATE_DIR%" mkdir "%STATE_DIR%" >nul 2>&1
icacls "%STATE_DIR%" /inheritance:r /grant:r "%USERNAME%:(OI)(CI)F" >nul 2>&1

set "SAFE_SER=!TARGET_SERIAL::=_!"
set "SAFE_SER=!SAFE_SER:.=_!"
set "TOKEN_FILE=%STATE_DIR%\session_!SAFE_SER!.key"
set "TOKEN_FILE_TMP=%STATE_DIR%\session_!SAFE_SER!.key.tmp"

call :find_helper_pid EXISTING_PID
if defined EXISTING_PID (
    echo [INFO] Existing Direct Helper detected ^(PID !EXISTING_PID!^). Checking health...
    if exist "%TOKEN_FILE%" (
        call :verify_ipc_and_registration "%TOKEN_FILE%" EXISTING_VERIFY_RC
        if "!EXISTING_VERIFY_RC!"=="0" (
            echo.
            echo ============================================================================
            echo   [SUCCESS] MacroX Direct Helper is ALREADY RUNNING and VERIFIED!
            echo   Device : !TARGET_SERIAL! ^(Android !ANDROID_REL!, API !ANDROID_SDK!^)
            echo   PID    : !EXISTING_PID!
            echo   Note   : Existing working session preserved without interruption.
            echo ============================================================================
            exit /b 0
        )
    )
    echo [WARN] Existing helper ^(PID !EXISTING_PID!^) is stale or unverified; stopping it cleanly...
    call :stop_existing_helper "!EXISTING_PID!" "%TOKEN_FILE%"
    call :find_helper_pid STILL_RUNNING_PID
    if defined STILL_RUNNING_PID (
        echo [ERROR] Could not stop existing helper ^(PID !STILL_RUNNING_PID!^). Aborting to avoid port conflict.
        goto :fail
    )
    echo [OK] Stale helper stopped cleanly.
)

:: ----------------------------------------------------------------------------
:: Step 7: Stage fresh 256-bit CSPRNG token into .tmp (never clobber working key)
:: ----------------------------------------------------------------------------
powershell -NoProfile -Command "$b = New-Object byte[] 32; [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); $hex = -join ($b | ForEach-Object { $_.ToString('x2') }); [System.IO.File]::WriteAllText($env:TOKEN_FILE_TMP, $hex + \"`n\", [System.Text.Encoding]::ASCII)" >nul 2>&1
if errorlevel 1 (
    echo [ERROR] Failed to generate cryptographic session token.
    goto :fail
)
icacls "%TOKEN_FILE_TMP%" /inheritance:r /grant:r "%USERNAME%:F" >nul 2>&1

:: ----------------------------------------------------------------------------
:: Step 8: Launch Direct Helper via native `app_process --nice-name=` + STDIN token
:: ----------------------------------------------------------------------------
echo [INFO] Launching Direct Helper daemon under ADB shell ^(UID 2000^)...
type "%TOKEN_FILE_TMP%" | "%ADB_BIN%" -s "!TARGET_SERIAL!" shell "IFS= read -r _tok; (printf '%%s\n' \"$_tok\" | nohup env CLASSPATH='!APK_PATH!' app_process /system/bin --nice-name=%HELPER_PROCESS_TAG% %HELPER_ENTRY_CLASS% --daemon --bind 127.0.0.1 --port %HELPER_IPC_PORT% --stdin-auth --channel %HELPER_CHANNEL% >/dev/null 2>&1 &); unset _tok" >nul 2>&1

timeout /t 2 /nobreak >nul

:: ----------------------------------------------------------------------------
:: Step 9: Verify process PID, authenticated IPC PING, AND MacroX registration
:: ----------------------------------------------------------------------------
call :find_helper_pid HELPER_PID
if not defined HELPER_PID (
    echo [ERROR] Direct Helper process was not detected after launch.
    echo         Direct Mode is NOT active.
    del /f /q "%TOKEN_FILE_TMP%" >nul 2>&1
    goto :fail
)
echo [OK] Direct Helper process running ^(PID !HELPER_PID!^).

set "VERIFY_RC=1"
for /l %%T in (1,1,5) do (
    if "!VERIFY_RC!" NEQ "0" (
        call :verify_ipc_and_registration "%TOKEN_FILE_TMP%" VERIFY_RC
        if "!VERIFY_RC!"=="2" (
            echo [INFO] Helper IPC OK, waiting for MacroX Binder session handoff ^(attempt %%T/5^)...
            timeout /t 1 /nobreak >nul
        ) else if "!VERIFY_RC!"=="1" (
            timeout /t 1 /nobreak >nul
        )
    )
)

if "!VERIFY_RC!"=="0" (
    move /y "%TOKEN_FILE_TMP%" "%TOKEN_FILE%" >nul 2>&1
    icacls "%TOKEN_FILE%" /inheritance:r /grant:r "%USERNAME%:F" >nul 2>&1
    echo.
    echo ============================================================================
    echo   [SUCCESS] MacroX Direct Helper is RUNNING, IPC-VERIFIED, and REGISTERED!
    echo   Device  : !TARGET_SERIAL! ^(Android !ANDROID_REL!, API !ANDROID_SDK!^)
    echo   Channel : %HELPER_CHANNEL%
    echo   PID     : !HELPER_PID!
    echo   Note    : Session token was NOT printed or logged.
    echo             You may now unplug USB. Re-activation is required after reboot.
    echo ============================================================================
    exit /b 0
)

:: Clean up newly spawned unverified helper so we never leave an orphan running
if "!VERIFY_RC!"=="2" (
    echo [ERROR] Direct Helper started, but MacroX did NOT confirm Binder session registration.
    echo         Open MacroX on your phone, keep it in foreground, and run this script again.
) else (
    echo [ERROR] Direct Helper started, but authenticated loopback IPC PING failed.
)
call :stop_existing_helper "!HELPER_PID!" "%TOKEN_FILE_TMP%"
del /f /q "%TOKEN_FILE_TMP%" >nul 2>&1
goto :fail

:: ============================================================================
:: Helper Subroutines
:: ============================================================================
:find_helper_pid
set "%~1="
for /f "tokens=1" %%P in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell "ps -A -o PID,NAME,ARGS 2>/dev/null" 2^>nul ^| findstr /C:"%HELPER_PROCESS_TAG%" /C:"%HELPER_ENTRY_CLASS%"') do (
    if not defined %~1 (
        echo %%P | findstr /R "^[0-9][0-9]*$" >nul 2>&1
        if not errorlevel 1 set "%~1=%%P"
    )
)
exit /b 0

:verify_ipc_and_registration
set "CHECK_KEY_FILE=%~1"
set "%~2=1"
set "DYN_FWD_PORT="
for /f "delims=" %%F in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" forward tcp:0 tcp:%HELPER_IPC_PORT% 2^>nul') do (
    if not defined DYN_FWD_PORT set "DYN_FWD_PORT=%%F"
)
if not defined DYN_FWD_PORT exit /b 0

set "CHECK_PORT=!DYN_FWD_PORT!"
powershell -NoProfile -Command ^
  "try {" ^
  "  $tok = [System.IO.File]::ReadAllText($env:CHECK_KEY_FILE).Trim();" ^
  "  $c = New-Object System.Net.Sockets.TcpClient('127.0.0.1', [int]$env:CHECK_PORT);" ^
  "  $c.ReceiveTimeout = 3000; $c.SendTimeout = 3000;" ^
  "  $s = $c.GetStream();" ^
  "  $w = New-Object System.IO.StreamWriter($s); $w.AutoFlush = $true;" ^
  "  $r = New-Object System.IO.StreamReader($s);" ^
  "  $w.WriteLine(('{\"cmd\":\"PING\",\"token\":\"' + $tok + '\"}'));" ^
  "  $resp = $r.ReadLine();" ^
  "  $c.Close();" ^
  "  if (-not $resp) { exit 1 }" ^
  "  $j = $resp | ConvertFrom-Json;" ^
  "  if ($j.status -ne 'OK') { exit 1 }" ^
  "  if ($j.macroxRegistered -eq $true) { exit 0 } else { exit 2 }" ^
  "} catch { exit 1 }" >nul 2>&1
set "PS_RC=!errorlevel!"
"%ADB_BIN%" -s "!TARGET_SERIAL!" forward --remove tcp:!DYN_FWD_PORT! >nul 2>&1
set "%~2=!PS_RC!"
exit /b 0

:stop_existing_helper
set "STOP_PID=%~1"
set "STOP_KEY_FILE=%~2"
if exist "!STOP_KEY_FILE!" (
    set "STOP_FWD_PORT="
    for /f "delims=" %%F in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" forward tcp:0 tcp:%HELPER_IPC_PORT% 2^>nul') do (
        if not defined STOP_FWD_PORT set "STOP_FWD_PORT=%%F"
    )
    if defined STOP_FWD_PORT (
        set "CHECK_KEY_FILE=!STOP_KEY_FILE!"
        set "CHECK_PORT=!STOP_FWD_PORT!"
        powershell -NoProfile -Command ^
          "try {" ^
          "  $tok = [System.IO.File]::ReadAllText($env:CHECK_KEY_FILE).Trim();" ^
          "  $c = New-Object System.Net.Sockets.TcpClient('127.0.0.1', [int]$env:CHECK_PORT);" ^
          "  $c.ReceiveTimeout = 2000; $c.SendTimeout = 2000;" ^
          "  $s = $c.GetStream();" ^
          "  $w = New-Object System.IO.StreamWriter($s); $w.AutoFlush = $true;" ^
          "  $r = New-Object System.IO.StreamReader($s);" ^
          "  $w.WriteLine(('{\"cmd\":\"CANCEL_INJECTION\",\"token\":\"' + $tok + '\"}')); $null = $r.ReadLine();" ^
          "  $w.WriteLine(('{\"cmd\":\"SHUTDOWN\",\"token\":\"' + $tok + '\"}')); $null = $r.ReadLine();" ^
          "  $c.Close();" ^
          "} catch {}" >nul 2>&1
        "%ADB_BIN%" -s "!TARGET_SERIAL!" forward --remove tcp:!STOP_FWD_PORT! >nul 2>&1
        timeout /t 1 /nobreak >nul
    )
)
"%ADB_BIN%" -s "!TARGET_SERIAL!" shell "kill -TERM !STOP_PID! 2>/dev/null" >nul 2>&1
timeout /t 1 /nobreak >nul
exit /b 0

:fail
echo.
echo [FAILED] MacroX Direct Mode activation did NOT succeed.
exit /b 1
