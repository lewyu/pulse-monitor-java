@echo off
setlocal EnableExtensions EnableDelayedExpansion
cd /d "%~dp0"

rem ============================================================
rem  Pulse one-click launcher for Windows
rem  Finds JDK 8+, builds the jar if missing, then starts
rem  pulse-web in embedded mode and opens the dashboard.
rem  To skip auto-open: set PULSE_NO_OPEN=1 before running.
rem  Extra WebMain args are passed through, e.g.
rem    start.cmd --port 8799 --token abc
rem ============================================================

set "ROOT=%~dp0"
set "JAR=%ROOT%pulse-web\target\pulse-web.jar"
set "CONFIG=%ROOT%config.json"
set "JAVA="

echo [1/3] Looking for JDK 8+ ...

if defined JAVA_HOME call :tryJava "%JAVA_HOME%\bin\java.exe"
if not defined JAVA if defined JAVA_HOME call :tryJava "%JAVA_HOME%\java.exe"
if not defined JAVA for /d %%D in ("%ProgramFiles%\Java\jdk1.8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%ProgramFiles(x86)%\Java\jdk1.8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%ProgramFiles%\Java\jdk-8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%ProgramFiles(x86)%\Java\jdk-8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%LOCALAPPDATA%\Programs\Eclipse Adoptium\jdk-8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%LOCALAPPDATA%\Programs\Microsoft\jdk-8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%USERPROFILE%\.jdks\jdk-8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /f "delims=" %%P in ('where java 2^>nul') do if not defined JAVA call :tryJava "%%P"

if not defined JAVA (
  echo [x] JDK 8+ not found. Install JDK 8 or set JAVA_HOME, then retry.
  pause
  exit /b 1
)
echo      Found: %JAVA%

rem Make Maven and child processes use this JDK too
for %%J in ("%JAVA%") do set "JAVA_HOME=%%~dpJ.."
for %%H in ("%JAVA_HOME%") do set "JAVA_HOME=%%~fH"

echo [2/3] Checking jar ...
if not exist "%JAR%" (
  echo      Jar missing, building automatically ...
  set "MVN="
  where mvn >nul 2>nul && set "MVN=mvn"
  if not defined MVN if exist "%USERPROFILE%\.workbuddy\tools\apache-maven-3.9.9\bin\mvn.cmd" set "MVN=%USERPROFILE%\.workbuddy\tools\apache-maven-3.9.9\bin\mvn.cmd"
  if not defined MVN (
    echo [x] Maven not found. Install Maven or run build.cmd first.
    pause
    exit /b 1
  )
  call "%MVN%" -B -DskipTests package
  if errorlevel 1 (
    echo [x] Build failed, aborting.
    pause
    exit /b 1
  )
)
if not exist "%JAR%" (
  echo [x] Jar still missing after build: %JAR%
  pause
  exit /b 1
)
echo      Jar ready: %JAR%

echo [3/3] Starting pulse-web (embedded collector) ...
set "OPEN_ARG=--open"
if /i "%PULSE_NO_OPEN%"=="1" set "OPEN_ARG="
echo      Dashboard: http://127.0.0.1:8777
echo      Press Ctrl+C to stop.
echo.

"%JAVA%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "%JAR%" --embedded --config "%CONFIG%" %OPEN_ARG% %*
set "RC=%ERRORLEVEL%"
echo.
echo [i] Service exited with code %RC%.
pause
exit /b %RC%

rem ---------- Subroutine: accept candidate java only if version >= 8 ----------
:tryJava
set "CANDIDATE=%~1"
if not defined CANDIDATE exit /b 1
if not exist "%CANDIDATE%" exit /b 1
set "VER="
for /f "tokens=3" %%V in ('^""%CANDIDATE%" -version 2^>^&1 ^| findstr /i "version"^"') do set "VER=%%V"
if not defined VER exit /b 1
set "VER=%VER:"=%"
set "MAJOR="
set "MINOR="
for /f "tokens=1,2 delims=." %%A in ("%VER%") do (
  set "MAJOR=%%A"
  set "MINOR=%%B"
)
rem JDK 8 reports version as 1.8.x, later JDKs as 8/11/17/21...
if "!MAJOR!"=="1" set "MAJOR=!MINOR!"
if not defined MAJOR exit /b 1
if !MAJOR! LSS 8 exit /b 1
set "JAVA=%CANDIDATE%"
exit /b 0
