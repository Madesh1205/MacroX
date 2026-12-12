@echo off
setlocal EnableExtensions EnableDelayedExpansion

:: ============================================================================
:: MacroX Direct Mode - Wireless ADB Activation Script (Windows 10/11)
:: Developer: MADNA Labs
:: Target App: MacroX (com.aistudio.gamemacro.kqvnpx) v1.3+ (versionCode >= 4)
::
:: Guarantees (C3, C4, M1, M5, L1, L2):
:: - Uses Android 11+ official Wireless Debugging paired via `adb pair`.
:: - Strict IPv4 octet (0-255) & port (1-65535) validation.
:: - Passes `--channel WIRELESS_ADB` and native `app_process --nice-name=`.
:: - Idempotent re-activation, atomic token staging, dynamic `adb forward tcp:0`,
::   and verified `macroxRegistered == true` before claiming SUCCESS.
:: - Never logs pairing codes, ADB keys, or session tokens.
:: ============================================================================

title MacroX Direct Mode - Wireless ADB Activator

set "APP_PACKAGE=com.aistudio.gamemacro.kqvnpx"
set "MIN_WIRELESS_SDK=30"
set "MIN_APP_VERSION_CODE=4"
set "HELPER_ENTRY_CLASS=com.example.direct.helper.DirectHelperMain"
set "HELPER_PROCESS_TAG=macrox_direct_helper"
set "HELPER_IPC_PORT=47821"
set "HELPER_CHANNEL=WIRELESS_ADB"
set "STATE_DIR=%LOCALAPPDATA%\MacroX"

echo.
echo ============================================================================
echo   MacroX Direct Mode - Wireless ADB Activator  (Android 11+ - v1.3+)
echo ============================================================================
echo   Requires Android 11+ Wireless Debugging paired via official `adb pair`.
echo   Pairing codes, ADB keys, and session tokens are NEVER printed or logged.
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
    :: Strict IPv4 octet (0-255) & TCP port (1-65535) validation (L2)
    powershell -NoProfile -Command ^
      "$ep = $env:WIFI_ENDPOINT.Trim();" ^
      "if ($ep -notmatch '^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3}):(\d{1,5})$') { exit 1 }" ^
      "$o = 1..4 | ForEach-Object { [int]$Matches[$_] };" ^
      "$p = [int]$Matches[5];" ^
      "if (($o | Where-Object { $_ -lt 0 -or $_ -gt 255 }).Count -gt 0) { exit 1 }" ^
      "if ($p -lt 1 -or $p -gt 65535) { exit 1 }" ^
      "exit 0" >nul 2>&1
    if errorlevel 1 (
        echo [ERROR] Invalid IPv4:PORT. Octets must be 0-255 and port must be 1-65535.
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

:: Verify MacroX installed, versionCode >= 4, & resolve base.apk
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

:: Probe Direct Helper entry point
echo [INFO] Probing Direct Helper entry point ^(%HELPER_ENTRY_CLASS%^)...
set "PROBE_OUT="
for /f "delims=" %%O in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell "CLASSPATH='!APK_PATH!' app_process /system/bin %HELPER_ENTRY_CLASS% --check-entrypoint" 2^>nul') do (
    set "PROBE_OUT=%%O"
)

if /i not "!PROBE_OUT!"=="MACROX_DIRECT_HELPER_READY" (
    echo [ERROR] Direct Helper entry point check failed ^(result: !PROBE_OUT!^).
    exit /b 2
)
echo [OK] Direct Helper entry point verified inside installed APK.

:: Idempotent check for already-running helper (C4)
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
            echo   [SUCCESS] MacroX Direct Helper is ALREADY RUNNING and VERIFIED over Wi-Fi!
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
        echo [ERROR] Could not stop existing helper ^(PID !STILL_RUNNING_PID!^). Aborting.
        goto :fail
    )
)

:: Stage fresh 256-bit CSPRNG token into .tmp
powershell -NoProfile -Command "$b = New-Object byte[] 32; [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); $hex = -join ($b | ForEach-Object { $_.ToString('x2') }); [System.IO.File]::WriteAllText($env:TOKEN_FILE_TMP, $hex + \"`n\", [System.Text.Encoding]::ASCII)" >nul 2>&1
if errorlevel 1 (
    echo [ERROR] Failed to generate cryptographic session token.
    goto :fail
)
icacls "%TOKEN_FILE_TMP%" /inheritance:r /grant:r "%USERNAME%:F" >nul 2>&1

:: Launch Direct Helper via native `app_process --nice-name=` + `--channel WIRELESS_ADB` + STDIN token
echo [INFO] Launching Direct Helper daemon over Wireless ADB ^(--channel %HELPER_CHANNEL%^)...
type "%TOKEN_FILE_TMP%" | "%ADB_BIN%" -s "!TARGET_SERIAL!" shell "IFS= read -r _tok; (printf '%%s\n' \"$_tok\" | nohup env CLASSPATH='!APK_PATH!' app_process /system/bin --nice-name=%HELPER_PROCESS_TAG% %HELPER_ENTRY_CLASS% --daemon --bind 127.0.0.1 --port %HELPER_IPC_PORT% --stdin-auth --channel %HELPER_CHANNEL% >/dev/null 2>&1 &); unset _tok" >nul 2>&1
timeout /t 2 /nobreak >nul

:: Verify process + authenticated loopback IPC PING + MacroX Binder registration
call :find_helper_pid HELPER_PID
if not defined HELPER_PID (
    echo [ERROR] Direct Helper process did not start. Direct Mode is NOT active.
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
    echo   Note    : You may now disable Wireless Debugging. Re-activate after reboot.
    echo ============================================================================
    exit /b 0
)

if "!VERIFY_RC!"=="2" (
    echo [ERROR] Direct Helper started, but MacroX did NOT confirm Binder session registration.
    echo         Open MacroX on your phone, keep it in foreground, and run this script again.
) else (
    echo [ERROR] Direct Helper IPC verification failed. Direct Mode is NOT verified active.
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
echo [FAILED] Wireless Direct Mode activation did NOT succeed.
exit /b 1
