@echo off
rem ============================================================
rem  Pulse 采集器（Windows）—— 只跑采集器，把数据推给 Web 层
rem
rem  参数与 Linux 版 start-collector.sh 保持一致：
rem    start-collector.cmd --push-to http://10.0.0.5:8777 --token secret --host-name web-01
rem    start-collector.cmd once        前台采一次并打印 JSON（不推送，排查采集本身）
rem    start-collector.cmd --help
rem
rem  前台运行：Ctrl+C 或关窗口即停止；开机自启请用「任务计划程序」。
rem  ------------------------------------------------------------
rem  重要：本文件必须保持 CRLF 换行 + GBK(936) 编码。
rem  cmd.exe 读 LF 结尾的批处理会丢字符（rem / cd / echo 都会被拆坏），
rem  UTF-8 的中文在中文控制台会显示成乱码。用编辑器另存时别改这两项。
rem ============================================================
setlocal EnableExtensions EnableDelayedExpansion
cd /d "%~dp0"

set "ROOT=%~dp0"
set "TARGET=%PULSE_PUSH_TO%"
if "%TARGET%"=="" set "TARGET=http://127.0.0.1:8777"
set "TOKEN=%PULSE_TOKEN%"
set "MYHOST=%PULSE_HOST_NAME%"
set "AGENT_PORT=%PULSE_AGENT_PORT%"
if "%AGENT_PORT%"=="" set "AGENT_PORT=8778"
set "AGENT_HOST=%PULSE_AGENT_HOST%"
if "%AGENT_HOST%"=="" set "AGENT_HOST=0.0.0.0"
set "INTERVAL=%PULSE_INTERVAL%"
set "MODE=start"
set "NO_BUILD=0"
set "DO_PAUSE=1"
if /i "%PULSE_NO_PAUSE%"=="1" set "DO_PAUSE=0"

rem ------------------------------------------------ 参数解析
rem 支持 --key value 与 --key=value 两种写法；单独一个 URL 视为 --push-to
:parse
if "%~1"=="" goto parsed
set "A=%~1"
set "HAS_EQ="
set "EQV="
if not "!A:~0,2!"=="--" goto no_split
rem 只有真的带等号、且等号后有值时才拆成 key/value（--token= 这种空值仍按缺参处理）
for /f "tokens=1,* delims==" %%X in ("!A!") do (
  if not "%%Y"=="" (
    set "A=%%X"
    set "EQV=%%Y"
    set "HAS_EQ=1"
  )
)
:no_split
if /i "!A!"=="-h" goto usage
if /i "!A!"=="--help" goto usage
if /i "!A!"=="/?" goto usage
if /i "!A!"=="once" goto mode_once
if /i "!A!"=="--once" goto mode_once
if /i "!A!"=="--no-build" goto opt_nobuild
if /i "!A!"=="--push-to" goto opt_push
if /i "!A!"=="--token" goto opt_token
if /i "!A!"=="--host-name" goto opt_host
if /i "!A!"=="--agent-port" goto opt_aport
if /i "!A!"=="--agent-host" goto opt_ahost
if /i "!A!"=="--interval" goto opt_interval
if "!A:~0,1!"=="-" goto unknown
set "TARGET=!A!"
shift
goto parse

:opt_push
set "VAL=%~2"
if defined HAS_EQ set "VAL=!EQV!"
if "!VAL!"=="" goto miss_val
set "TARGET=!VAL!"
goto consume

:opt_token
set "VAL=%~2"
if defined HAS_EQ set "VAL=!EQV!"
if "!VAL!"=="" goto miss_val
set "TOKEN=!VAL!"
goto consume

:opt_host
set "VAL=%~2"
if defined HAS_EQ set "VAL=!EQV!"
if "!VAL!"=="" goto miss_val
set "MYHOST=!VAL!"
goto consume

:opt_aport
set "VAL=%~2"
if defined HAS_EQ set "VAL=!EQV!"
if "!VAL!"=="" goto miss_val
set "AGENT_PORT=!VAL!"
goto consume

:opt_ahost
set "VAL=%~2"
if defined HAS_EQ set "VAL=!EQV!"
if "!VAL!"=="" goto miss_val
set "AGENT_HOST=!VAL!"
goto consume

:opt_interval
set "VAL=%~2"
if defined HAS_EQ set "VAL=!EQV!"
if "!VAL!"=="" goto miss_val
set "INTERVAL=!VAL!"
goto consume

:consume
if defined HAS_EQ (set "HAS_EQ=" & shift) else (shift & shift)
goto parse

:mode_once
set "MODE=once"
shift
goto parse

:opt_nobuild
set "NO_BUILD=1"
shift
goto parse

:unknown
echo [x] 未知参数: %~1
echo     用 --help 查看用法
goto fail

:miss_val
echo [x] !A! 后面缺少取值
goto fail

rem ------------------------------------------------ 参数检查
:parsed
if "!TARGET:~-1!"=="/" set "TARGET=!TARGET:~0,-1!"
if /i not "!TARGET:~0,4!"=="http" (
  echo [x] Web 地址要以 http:// 开头，当前是: !TARGET!
  echo     例: --push-to http://10.0.0.5:8777
  goto fail
)
set "PORTBAD="
if "!AGENT_PORT!"=="" set "PORTBAD=1"
for /f "delims=0123456789" %%A in ("!AGENT_PORT!") do set "PORTBAD=1"
if defined PORTBAD (
  echo [x] --agent-port 必须是数字（0 表示关闭诊断端点），当前是: !AGENT_PORT!
  goto fail
)

echo [1/4] 查找 JDK 8+ ...
set "JAVA="
if defined JAVA_HOME call :tryJava "%JAVA_HOME%\bin\java.exe"
if not defined JAVA if defined JAVA_HOME call :tryJava "%JAVA_HOME%\java.exe"
if not defined JAVA for /d %%D in ("%ProgramFiles%\Java\jdk1.8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%ProgramFiles%\Java\jdk-8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%ProgramFiles(x86)%\Java\jdk1.8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%LOCALAPPDATA%\Programs\Eclipse Adoptium\jdk-8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%LOCALAPPDATA%\Programs\Microsoft\jdk-8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /d %%D in ("%USERPROFILE%\.jdks\jdk-8*") do if not defined JAVA call :tryJava "%%~D\bin\java.exe"
if not defined JAVA for /f "delims=" %%P in ('where java 2^>nul') do if not defined JAVA call :tryJava "%%P"
if not defined JAVA (
  echo [x] 未找到 JDK 8+。安装 JDK 8 或设置 JAVA_HOME 后重试。
  goto fail
)
echo       Found: %JAVA%

echo [2/4] 准备 jar ...
set "JAR=%ROOT%pulse-collector\target\pulse-collector.jar"
if exist "%JAR%" goto jar_ok
set "JAR=%ROOT%pulse-collector.jar"
if exist "%JAR%" goto jar_ok
if "%NO_BUILD%"=="1" goto no_jar
if not exist "%ROOT%pom.xml" goto no_jar
echo       jar 缺失，自动构建 pulse-collector ...
set "MVN="
where mvn >nul 2>nul && set "MVN=mvn"
if not defined MVN if exist "%USERPROFILE%\.workbuddy\tools\apache-maven-3.9.9\bin\mvn.cmd" set "MVN=%USERPROFILE%\.workbuddy\tools\apache-maven-3.9.9\bin\mvn.cmd"
if not defined MVN (
  echo [x] 未找到 Maven：先双击 build.cmd，或把 pulse-collector.jar 放到本目录。
  goto fail
)
call "%MVN%" -B -DskipTests -pl pulse-collector -am package
if errorlevel 1 (
  echo [x] 构建失败，请看上面的 Maven 输出。
  goto fail
)
set "JAR=%ROOT%pulse-collector\target\pulse-collector.jar"
if not exist "%JAR%" goto no_jar
:jar_ok
echo       Jar: %JAR%

set "EXTRA="
if not "%TOKEN%"=="" set "EXTRA=%EXTRA% --token "%TOKEN%""
if not "%MYHOST%"=="" set "EXTRA=%EXTRA% --host-name "%MYHOST%""
if not "%INTERVAL%"=="" set "EXTRA=%EXTRA% --interval %INTERVAL%"

if /i "!MODE!"=="once" goto do_once

echo [3/4] 检查诊断端口 %AGENT_PORT% ...
if "%AGENT_PORT%"=="0" goto port_ok
netstat -ano | findstr /c:":%AGENT_PORT% " | findstr /c:"LISTENING" >nul 2>nul
if not errorlevel 1 (
  echo [x] 端口 %AGENT_PORT% 已被占用：同一台机器只应跑一个采集器。
  echo     先关掉在跑的那个，或 --agent-port 8779，或 --agent-port 0 关掉诊断端点。
  goto fail
)
:port_ok

echo [4/4] 启动 pulse-collector ...

echo       推送:   %TARGET%
if defined MYHOST (echo       主机名: %MYHOST%) else (echo       主机名: 默认取计算机名 %COMPUTERNAME%)
if not "%AGENT_PORT%"=="0" echo       诊断:   http://127.0.0.1:%AGENT_PORT%/snapshot
if "%TOKEN%"=="" echo [warn] 没给 --token：Web 一旦开了口令，/api/ingest 会一直 401，面板里看不到这台机器。
echo       前台运行，Ctrl+C 停止。
echo.

"%JAVA%" -jar "%JAR%" --push-to "!TARGET!" --agent-port %AGENT_PORT% --agent-host "%AGENT_HOST%"!EXTRA!
set "RC=%ERRORLEVEL%"
echo.
echo [i] 采集器已退出，返回码 %RC%。
echo     推送失败会持续重试并打印「推送失败：...」；401 表示 token 与 Web 不一致。
goto done

:do_once
echo [i] 采一次并打印 JSON（不推送）...
"%JAVA%" -jar "%JAR%" --once!EXTRA!
set "RC=%ERRORLEVEL%"
goto done

:done
if "%DO_PAUSE%"=="1" pause
endlocal & exit /b %RC%

:no_jar
echo [x] 找不到 pulse-collector.jar，且当前目录不是源码仓库（没有 pom.xml）。
echo     把 jar 放到: %ROOT%pulse-collector.jar
goto fail

:usage
echo Pulse 采集器（Windows）
echo.
echo 用法: start-collector.cmd [once] [选项]
echo.
echo 选项:
echo   --push-to URL       Web 层地址，默认 http://127.0.0.1:8777（跨机必填）
echo   --token 口令        与 Web 的 PULSE_TOKEN 一致；不一致时 /api/ingest 会 401
echo   --host-name 名字    上报给面板的主机名，默认取计算机名；多机部署要唯一
echo   --agent-port N      本机诊断端口，默认 8778；0 表示关闭
echo   --agent-host IP     诊断端点绑定地址，默认 0.0.0.0（Web 要回连 /detail）
echo   --interval 秒       初始采样间隔，默认 2；推模式下会被 Web 配置覆盖
echo   --no-build          缺 jar 时不自动构建
echo   --help              显示本帮助
echo.
echo 子命令:
echo   once                采一次并打印 JSON，不推送（排查采集本身）
echo.
echo 环境变量: PULSE_PUSH_TO / PULSE_TOKEN / PULSE_HOST_NAME / PULSE_AGENT_PORT
echo           PULSE_AGENT_HOST / PULSE_INTERVAL / PULSE_NO_PAUSE=1
echo.
echo 示例:
echo   start-collector.cmd --push-to http://10.0.0.5:8777 --token mypass --host-name web-01
echo   start-collector.cmd once
echo.
if "%DO_PAUSE%"=="1" pause
endlocal & exit /b 0

:fail
echo.
if "%DO_PAUSE%"=="1" pause
endlocal & exit /b 1

rem ---------- 子程序: 只接受 8 及以上版本的 JDK ----------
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
if "!MAJOR!"=="1" set "MAJOR=!MINOR!"
if not defined MAJOR exit /b 1
if !MAJOR! LSS 8 exit /b 1
set "JAVA=%CANDIDATE%"
exit /b 0
