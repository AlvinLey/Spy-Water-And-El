@echo off
setlocal enabledelayedexpansion
rem ============================================================
rem  Local real compile check for the SpyWE android app.
rem
rem  Compiles the Java sources against a REAL android.jar so that
rem  Android API existence, signatures and CHECKED EXCEPTIONS are all
rem  enforced exactly like CI does. This catches the class of error a
rem  hand-written org.json stub could never catch.
rem
rem  Prerequisite: .tools\platform-34\android-34\android.jar
rem  Usage:  android\check.bat        exit 0 = clean
rem
rem  ASCII-only on purpose: cmd parses batch files in the console
rem  codepage, so non-ASCII comments can split a line into commands.
rem
rem  No javac @argfile: javac treats backslash inside argfiles as an
rem  escape and eats the Windows path separators.
rem ============================================================

set "JAR=%~dp0..\.tools\platform-34\android-34\android.jar"
set "SRC=%~dp0app\src\main\java\io\qvx7n\meter"
set "OUT=%TEMP%\spywe-check"
set "JAVAC=C:\Program Files\Java\jdk1.8.0_221\bin\javac.exe"

if not exist "%JAR%" (
  echo [ERROR] android.jar not found at: %JAR%
  exit /b 2
)
if not exist "%SRC%" (
  echo [ERROR] source dir not found: %SRC%
  exit /b 2
)

if exist "%OUT%" rmdir /s /q "%OUT%"
mkdir "%OUT%"

set "FILES="
for %%f in ("%SRC%\*.java") do set FILES=!FILES! "%%~f"
if "!FILES!"=="" (
  echo [ERROR] no java sources found under %SRC%
  exit /b 2
)

"%JAVAC%" -Xmaxerrs 100000 -encoding UTF-8 -proc:none -cp "%JAR%" -d "%OUT%" !FILES!
if errorlevel 1 (
  echo.
  echo [FAIL] compile errors above
  exit /b 1
)

echo [OK] compiles clean against real android.jar
exit /b 0