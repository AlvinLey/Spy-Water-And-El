@echo off
chcp 65001 >nul
cd /d "%~dp0"
title Water / Electricity Monitor

rem ============================================================
rem  Double-click this file to start the monitor.
rem  The dashboard opens automatically in your browser.
rem  Close this window to stop, or double-click the stop script.
rem
rem  This file is intentionally ASCII-only: batch files are parsed
rem  in the console codepage, so non-ASCII bytes inside rem/echo
rem  can be mis-decoded and split a line into extra commands.
rem ============================================================

where node >nul 2>nul
if errorlevel 1 (
  echo [ERROR] Node.js not found. Install it first: https://nodejs.org
  pause
  exit /b 1
)

call :findpid
if defined RPID goto :already

echo.
echo   Starting...  panel: http://127.0.0.1:8770
echo   Close this window to stop, or double-click the stop script.
echo.
node server.js
echo.
echo Server stopped.
pause
exit /b 0

:already
echo.
echo   Already running on port 8770  (PID %RPID%)
echo   Opening the panel...
start "" http://127.0.0.1:8770
timeout /t 3 >nul 2>nul
exit /b 0

rem -- find the node process listening on 8770 -------------------
:findpid
set "RPID="
for /f "tokens=5" %%p in ('netstat -ano -p TCP ^| findstr /I "LISTENING" ^| findstr /C:":8770 "') do set "RPID=%%p"
if not defined RPID exit /b 0
tasklist /FI "PID eq %RPID%" 2>nul | findstr /I "node.exe" >nul
if errorlevel 1 set "RPID="
exit /b 0