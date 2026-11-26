@echo off
rem Pulse - 一键构建（生成 pulse-collector.jar / pulse-web.jar）
setlocal
cd /d "%~dp0"

set "MVN="
where mvn >nul 2>nul && set "MVN=mvn"
if not defined MVN if exist "%USERPROFILE%\.workbuddy\tools\apache-maven-3.9.9\bin\mvn.cmd" set "MVN=%USERPROFILE%\.workbuddy\tools\apache-maven-3.9.9\bin\mvn.cmd"

if not defined MVN (
  echo [x] 未找到 Maven。请安装 Maven，或用 IntelliJ IDEA 直接打开本目录的 pom.xml 构建。
  pause
  exit /b 1
)

call "%MVN%" -B -DskipTests package
if errorlevel 1 (
  echo [x] 构建失败
  pause
  exit /b 1
)
echo.
echo [ok] 构建完成：
echo      pulse-web\target\pulse-web.jar        （Web 层）
echo      pulse-collector\target\pulse-collector.jar （采集器）
pause
