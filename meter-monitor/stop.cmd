@echo off
chcp 65001 >nul
cd /d "%~dp0"
title Stop Water / Electricity Monitor

rem ============================================================
rem  Double-click to stop the monitor (looks up the process by
rem  port 8770). It first makes sure the owner is node.exe and
rem  refuses to kill anything else.
rem
rem  ASCII-only on purpose - see start.cmd for the reason.
rem ============================================================

set "RPID="
for /f "tokens=5" %%p in ('netstat -ano -p TCP ^| findstr /I "LISTENING" ^| findstr /C:":8770 "') do set "RPID=%%p"

if not defined RPID (
  echo.
  echo   Not running - nothing to stop.
  timeout /t 3 >nul 2>nul
  exit /b 0
)

tasklist /FI "PID eq %RPID%" 2>nul | findstr /I "node.exe" >nul
if errorlevel 1 (
  echo.
  echo   Port 8770 is held by PID %RPID%, which is not node.exe.
  echo   Refusing to kill it. Stop it yourself if you know what it is.
  pause
  exit /b 1
)

echo.
echo   Stopping monitor  ^(PID %RPID%^) ...
taskkill /F /PID %RPID% >nul 2>nul
if errorlevel 1 (
  echo   [ERROR] Failed to stop. Try running as administrator.
  pause
  exit /b 1
)

echo   Stopped. History in data\readings.json is kept.
timeout /t 3 >nul 2>nul
exit /b 0