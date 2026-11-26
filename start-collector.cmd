@echo off
rem Pulse 采集器 —— 独立进程，把数据推给 Web 层
rem 用法：start-collector.cmd [Web 地址]，默认 http://127.0.0.1:8777
setlocal
cd /d "%~dp0"

set "JAVA=java"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"

set "TARGET=%~1"
if "%TARGET%"=="" set "TARGET=http://127.0.0.1:8777"

if not exist "pulse-collector\target\pulse-collector.jar" (
  echo [x] 还没构建，请先双击 build.cmd
  pause
  exit /b 1
)

echo 推送到 %TARGET%
"%JAVA%" -jar "pulse-collector\target\pulse-collector.jar" --push-to "%TARGET%" --agent-port 8778
pause
