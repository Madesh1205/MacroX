@echo off
setlocal EnableExtensions EnableDelayedExpansion

:: ============================================================================
:: MacroX Direct Mode - Status Diagnostic Script (Windows 10/11)
:: Developer: MADNA Labs
:: Target App: MacroX (com.aistudio.gamemacro.kqvnpx) v1.3+
:: ============================================================================

title MacroX Direct Mode - Status Check

set "APP_PACKAGE=com.aistudio.gamemacro.kqvnpx"
set "MIN_APP_VERSION_CODE=4"
set "HELPER_ENTRY_CLASS=com.example.direct.helper.DirectHelperMain"
set "HELPER_PROCESS_TAG=macrox_direct_helper"
set "HELPER_IPC_PORT=47821"
set "STATE_DIR=%LOCALAPPDATA%\MacroX"

echo.
echo ============================================================================
echo   MacroX Direct Mode - Diagnostic Status  (MADNA Labs - v1.3+)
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
    exit /b 1
)

:: Detect authorized devices
set /a AUTH_COUNT=0
for /f "skip=1 tokens=1,2" %%D in ('"%ADB_BIN%" devices 2^>nul') do (
    if /i "%%E"=="device" (
        set /a AUTH_COUNT+=1
        set "DEV_!AUTH_COUNT!=%%D"
    ) else if not "%%D"=="" (
        echo [WARN] Detected non-ready device: %%D ^(state: %%E^)
    )
)

if !AUTH_COUNT! EQU 0 (
    echo   Connected Device    : NONE ^(No authorized ADB device^)
    echo   Android Version     : N/A
    echo   MacroX Installed    : UNKNOWN
    echo   Helper Running      : UNKNOWN
    echo   IPC Connection      : DISCONNECTED
    echo   Binder Registration : UNKNOWN
    echo   Direct Mode Status  : INACTIVE
    exit /b 1
)

if !AUTH_COUNT! EQU 1 (
    set "TARGET_SERIAL=!DEV_1!"
) else (
    echo Multiple authorized devices detected:
    for /l %%I in (1,1,!AUTH_COUNT!) do (
        echo   [%%I] !DEV_%%I!
    )
    set /p "CHOICE=Select device number ^(1-!AUTH_COUNT!^): "
    set "TARGET_SERIAL="
    for /l %%I in (1,1,!AUTH_COUNT!) do (
        if "!CHOICE!"=="%%I" set "TARGET_SERIAL=!DEV_%%I!"
    )
    if not defined TARGET_SERIAL (
        echo [ERROR] Invalid selection.
        exit /b 1
    )
)

:: Gather device info
set "DEV_MODEL=Unknown"
set "ANDROID_REL=Unknown"
set "ANDROID_SDK=0"
for /f "delims=" %%M in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell getprop ro.product.model 2^>nul') do set "DEV_MODEL=%%M"
for /f "delims=" %%R in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell getprop ro.build.version.release 2^>nul') do set "ANDROID_REL=%%R"
for /f "delims=" %%K in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell getprop ro.build.version.sdk 2^>nul') do set "ANDROID_SDK=%%K"

:: Gather MacroX installation info
set "RAW_PM_PATH="
for /f "delims=" %%P in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell pm path %APP_PACKAGE% 2^>nul') do (
    echo %%P | findstr /C:"base.apk" >nul 2>&1
    if not errorlevel 1 (
        set "RAW_PM_PATH=%%P"
    ) else if not defined RAW_PM_PATH (
        set "RAW_PM_PATH=%%P"
    )
)

set "MACROX_STATUS=NOT INSTALLED"
set "APK_PATH="
set "APP_VER_NAME=N/A"
set "APP_VER_CODE=0"
set "ENTRYPOINT_STATUS=NOT CHECKED"
set "ENTRYPOINT_PRESENT=0"
if defined RAW_PM_PATH (
    set "APK_PATH=!RAW_PM_PATH:package:=!"
    set "APK_PATH=!APK_PATH: =!"
    for /f "tokens=2 delims==" %%V in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell dumpsys package %APP_PACKAGE% 2^>nul ^| findstr /C:"versionName="') do (
        if "!APP_VER_NAME!"=="N/A" set "APP_VER_NAME=%%V"
    )
    for /f "tokens=1" %%C in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell dumpsys package %APP_PACKAGE% 2^>nul ^| findstr /C:"versionCode="') do (
        if "!APP_VER_CODE!"=="0" (
            set "RAW_VC=%%C"
            set "APP_VER_CODE=!RAW_VC:versionCode=!"
            set "APP_VER_CODE=!APP_VER_CODE:~1!"
        )
    )
    set "MACROX_STATUS=INSTALLED (v!APP_VER_NAME!, versionCode !APP_VER_CODE!)"

    set "PROBE_OUT="
    for /f "delims=" %%O in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell "CLASSPATH='!APK_PATH!' app_process /system/bin %HELPER_ENTRY_CLASS% --check-entrypoint" 2^>nul') do (
        set "PROBE_OUT=%%O"
    )
    if /i "!PROBE_OUT!"=="MACROX_DIRECT_HELPER_READY" (
        set "ENTRYPOINT_STATUS=PRESENT"
        set "ENTRYPOINT_PRESENT=1"
    ) else (
        set "ENTRYPOINT_STATUS=MISSING (Upgrade MacroX to v1.3+ / versionCode %MIN_APP_VERSION_CODE%+)"
        set "ENTRYPOINT_PRESENT=0"
    )
)

:: Check helper process via ps -A -o PID,NAME,ARGS
set "HELPER_PID="
for /f "tokens=1" %%P in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell "ps -A -o PID,NAME,ARGS 2>/dev/null" 2^>nul ^| findstr /C:"%HELPER_PROCESS_TAG%" /C:"%HELPER_ENTRY_CLASS%"') do (
    if not defined HELPER_PID (
        echo %%P | findstr /R "^[0-9][0-9]*$" >nul 2>&1
        if not errorlevel 1 set "HELPER_PID=%%P"
    )
)

set "HELPER_STATUS=STOPPED"
set "IPC_STATUS=NOT CONNECTED"
set "BINDER_STATUS=NOT REGISTERED"
set "DIRECT_STATUS=INACTIVE"

if defined RAW_PM_PATH if "!ENTRYPOINT_PRESENT!"=="0" (
    set "DIRECT_STATUS=UPGRADE REQUIRED (MacroX v1.3+ required for Direct Mode)"
)

if defined HELPER_PID (
    set "HELPER_STATUS=RUNNING (PID !HELPER_PID!)"
    set "SAFE_SER=!TARGET_SERIAL::=_!"
    set "SAFE_SER=!SAFE_SER:.=_!"
    set "TOKEN_FILE=%STATE_DIR%\session_!SAFE_SER!.key"

    if exist "!TOKEN_FILE!" (
        set "DYN_FWD_PORT="
        for /f "delims=" %%F in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" forward tcp:0 tcp:%HELPER_IPC_PORT% 2^>nul') do (
            if not defined DYN_FWD_PORT set "DYN_FWD_PORT=%%F"
        )
        if defined DYN_FWD_PORT (
            set "CHECK_PORT=!DYN_FWD_PORT!"
            powershell -NoProfile -Command ^
              "try {" ^
              "  $tok = [System.IO.File]::ReadAllText($env:TOKEN_FILE).Trim();" ^
              "  $c = New-Object System.Net.Sockets.TcpClient('127.0.0.1', [int]$env:CHECK_PORT);" ^
              "  $c.ReceiveTimeout = 2500; $c.SendTimeout = 2500;" ^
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
            if "!PS_RC!"=="0" (
                set "IPC_STATUS=AUTHENTICATED (PING OK)"
                set "BINDER_STATUS=REGISTERED WITH MACROX"
                set "DIRECT_STATUS=ACTIVE (Verified)"
            ) else if "!PS_RC!"=="2" (
                set "IPC_STATUS=AUTHENTICATED (PING OK)"
                set "BINDER_STATUS=PENDING (Open MacroX app on phone)"
                set "DIRECT_STATUS=DEGRADED (Helper running; MacroX not yet registered)"
            ) else (
                set "IPC_STATUS=FAILED (Helper running but IPC PING failed)"
                set "BINDER_STATUS=UNVERIFIED"
                set "DIRECT_STATUS=DEGRADED / UNVERIFIED"
            )
        )
    ) else (
        set "IPC_STATUS=UNVERIFIED (Activated from Shizuku or another PC - no local key)"
        set "BINDER_STATUS=VERIFY IN MACROX APP"
        set "DIRECT_STATUS=HELPER RUNNING (Verify status inside MacroX app)"
    )
)

echo   Connected Device    : !TARGET_SERIAL! ^(!DEV_MODEL!^)
echo   Android Version     : Android !ANDROID_REL! ^(API !ANDROID_SDK!^)
echo   MacroX Installed    : !MACROX_STATUS!
echo   Helper Entry Point  : !ENTRYPOINT_STATUS!
echo   Helper Running      : !HELPER_STATUS!
echo   IPC Connection      : !IPC_STATUS!
echo   Binder Registration : !BINDER_STATUS!
echo   Direct Mode Status  : !DIRECT_STATUS!
echo.
exit /b 0
