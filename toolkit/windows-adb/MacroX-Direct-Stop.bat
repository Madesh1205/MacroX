@echo off
setlocal EnableExtensions EnableDelayedExpansion

:: ============================================================================
:: MacroX Direct Mode - Graceful Stop Script (Windows 10/11)
:: Developer: MADNA Labs
:: Target App: MacroX (com.aistudio.gamemacro.kqvnpx)
::
:: Sends an authenticated SHUTDOWN command to the Direct Helper so it releases
:: all active injected pointers cleanly and exits WITHOUT force-stopping MacroX.
:: ============================================================================

title MacroX Direct Mode - Stop Helper

set "APP_PACKAGE=com.aistudio.gamemacro.kqvnpx"
set "HELPER_PROCESS_TAG=macrox_direct_helper"
set "HELPER_IPC_PORT=47821"
set "LOCAL_FWD_PORT=47821"
set "STATE_DIR=%LOCALAPPDATA%\MacroX"

echo.
echo ============================================================================
echo   MacroX Direct Mode - Stop Direct Helper  (MADNA Labs)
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

:: Select authorized device (reject unauthorized/offline)
set /a AUTH_COUNT=0
for /f "skip=1 tokens=1,2" %%D in ('"%ADB_BIN%" devices 2^>nul') do (
    if /i "%%E"=="device" (
        set /a AUTH_COUNT+=1
        set "DEV_!AUTH_COUNT!=%%D"
    ) else if not "%%D"=="" (
        echo [WARN] Skipping non-ready device %%D ^(state: %%E^)
    )
)

if !AUTH_COUNT! EQU 0 (
    echo [ERROR] No authorized Android device connected.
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
echo [OK] Target device: !TARGET_SERIAL!

:: Check if helper is running
set "HELPER_PID="
for /f "tokens=2" %%P in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell ps -A 2^>nul ^| findstr /C:"%HELPER_PROCESS_TAG%"') do (
    if not defined HELPER_PID set "HELPER_PID=%%P"
)

set "SAFE_SER=!TARGET_SERIAL::=_!"
set "SAFE_SER=!SAFE_SER:.=_!"
set "TOKEN_FILE=%STATE_DIR%\session_!SAFE_SER!.key"

if not defined HELPER_PID (
    echo [INFO] Direct Helper process ^(%HELPER_PROCESS_TAG%^) is not running on !TARGET_SERIAL!.
    if exist "%TOKEN_FILE%" del /f /q "%TOKEN_FILE%" >nul 2>&1
    echo [OK] Nothing to stop. MacroX app was NOT force-stopped.
    exit /b 0
)

echo [INFO] Direct Helper detected ^(PID !HELPER_PID!^). Requesting authenticated shutdown...

:: Step 1: Attempt authenticated SHUTDOWN (releases all active pointers first)
if exist "%TOKEN_FILE%" (
    "%ADB_BIN%" -s "!TARGET_SERIAL!" forward tcp:%LOCAL_FWD_PORT% tcp:%HELPER_IPC_PORT% >nul 2>&1
    powershell -NoProfile -Command ^
      "$tok = [System.IO.File]::ReadAllText($env:TOKEN_FILE).Trim();" ^
      "$c = New-Object System.Net.Sockets.TcpClient('127.0.0.1', %LOCAL_FWD_PORT%);" ^
      "$c.ReceiveTimeout = 3000; $c.SendTimeout = 3000;" ^
      "$s = $c.GetStream();" ^
      "$w = New-Object System.IO.StreamWriter($s); $w.AutoFlush = $true;" ^
      "$r = New-Object System.IO.StreamReader($s);" ^
      "$w.WriteLine(('{\"cmd\":\"CANCEL_INJECTION\",\"token\":\"' + $tok + '\"}'));" ^
      "$null = $r.ReadLine();" ^
      "$w.WriteLine(('{\"cmd\":\"SHUTDOWN\",\"token\":\"' + $tok + '\"}'));" ^
      "$null = $r.ReadLine();" ^
      "$c.Close();" >nul 2>&1
    "%ADB_BIN%" -s "!TARGET_SERIAL!" forward --remove tcp:%LOCAL_FWD_PORT% >nul 2>&1
    timeout /t 1 /nobreak >nul
) else (
    echo [WARN] Local session token not found for this PC; sending SIGTERM to helper PID only.
    "%ADB_BIN%" -s "!TARGET_SERIAL!" shell "kill -TERM !HELPER_PID!" >nul 2>&1
    timeout /t 1 /nobreak >nul
)

:: Step 2: Verify helper has stopped (escalate SIGTERM on helper PID only if needed; NEVER force-stop MacroX)
set "STILL_PID="
for /f "tokens=2" %%P in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell ps -A 2^>nul ^| findstr /C:"%HELPER_PROCESS_TAG%"') do (
    if not defined STILL_PID set "STILL_PID=%%P"
)

if defined STILL_PID (
    echo [WARN] Helper still exiting ^(PID !STILL_PID!^); sending SIGTERM to helper process...
    "%ADB_BIN%" -s "!TARGET_SERIAL!" shell "kill -TERM !STILL_PID!" >nul 2>&1
    timeout /t 1 /nobreak >nul
)

set "VERIFY_PID="
for /f "tokens=2" %%P in ('"%ADB_BIN%" -s "!TARGET_SERIAL!" shell ps -A 2^>nul ^| findstr /C:"%HELPER_PROCESS_TAG%"') do (
    if not defined VERIFY_PID set "VERIFY_PID=%%P"
)

if exist "%TOKEN_FILE%" del /f /q "%TOKEN_FILE%" >nul 2>&1

if defined VERIFY_PID (
    echo [ERROR] Direct Helper ^(PID !VERIFY_PID!^) is still running.
    echo         Try running stop again or restart the device. MacroX was NOT force-stopped.
    exit /b 1
)

echo.
echo ============================================================================
echo   [SUCCESS] Direct Helper stopped cleanly and session key cleared.
echo   MacroX ^(%APP_PACKAGE%^) was NOT force-stopped and remains in standard mode.
echo ============================================================================
exit /b 0
