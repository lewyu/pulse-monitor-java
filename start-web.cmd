@echo off
rem Pulse Web —— 单进程模式（内置采集器），双击即可用
setlocal
cd /d "%~dp0"

set "JAVA=java"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"

if not exist "pulse-web\target\pulse-web.jar" (
  echo [x] 还没构建，请先双击 build.cmd
  pause
  exit /b 1
)

"%JAVA%" -jar "pulse-web\target\pulse-web.jar" --embedded --open %*
pause
