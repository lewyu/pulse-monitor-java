#!/usr/bin/env bash
# Pulse 单机 Linux 一键启动脚本（双层后台托管）
#
# 与 start.sh 的区别：
#   start.sh        —— 前台单进程（Web 内嵌采集器），Ctrl+C 退出，适合快速体验
#   start-linux.sh  —— 本脚本，一键把 Web + Collector 两层都拉起来并后台运行，
#                      提供 start/stop/restart/status 管理，适合单机 Linux 长期驻留
#   start-collector.sh —— 只跑采集器（Web 在别的机器上时用这个），参数更少
#
# 无需 root、无需 systemd，PID 与日志落在 .run/ 目录。
#
# 用法:
#   ./start-linux.sh                      一键启动（默认双层分离，后台）
#   ./start-linux.sh start                同上
#   ./start-linux.sh stop                 停止全部进程
#   ./start-linux.sh restart              重启
#   ./start-linux.sh status               查看运行状态
#   ./start-linux.sh start --port 8799 --token secret
#   ./start-linux.sh start --embedded     只起单进程（Web 内嵌采集器）
#   ./start-linux.sh --help               查看全部选项
#
# 亦可用环境变量设默认值：PULSE_HOST / PULSE_PORT / PULSE_TOKEN / PULSE_HOST_NAME /
# PULSE_AGENT_PORT / PULSE_INTERVAL / PULSE_JAVA_HOME
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUN_DIR="$ROOT/.run"
LOG_DIR="$RUN_DIR/logs"
WEB_PID="$RUN_DIR/web.pid"
COLLECTOR_PID="$RUN_DIR/collector.pid"
META="$RUN_DIR/meta.env"
WEB_LOG="$LOG_DIR/web.log"
COLLECTOR_LOG="$LOG_DIR/collector.log"
WEB_JAR="$ROOT/pulse-web/target/pulse-web.jar"
COLLECTOR_JAR="$ROOT/pulse-collector/target/pulse-collector.jar"
CONFIG="$ROOT/config.json"

# 默认值（环境变量可覆盖，命令行参数优先级最高）
HOST="${PULSE_HOST:-0.0.0.0}"
PORT="${PULSE_PORT:-8777}"
TOKEN="${PULSE_TOKEN:-}"
AGENT_PORT="${PULSE_AGENT_PORT:-8778}"
HOST_NAME="${PULSE_HOST_NAME:-}"
INTERVAL="${PULSE_INTERVAL:-}"
EMBEDDED=0
OPEN=0
NO_BUILD=0
ACTION="start"

info() { printf '%s\n' "$*"; }
warn() { printf '[!] %s\n' "$*" >&2; }
die() { printf '[x] %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<'EOF'
Pulse 单机 Linux 一键启动脚本

用法: ./start-linux.sh [start|stop|restart|status] [选项]

子命令（默认 start）:
  start       一键启动（默认双层：Web + Collector，后台运行）
  stop        停止全部进程
  restart     重启（先 stop 再 start）
  status      查看运行状态

选项:
  --host <ip>        Web 监听地址，默认 0.0.0.0（局域网可访问面板）
  --port <n>         Web 端口，默认 8777
  --token <s>        接口口令，同时传给 Web 与 Collector
  --config <path>    配置文件路径，默认 ./config.json
  --agent-port <n>   Collector 诊断端口，默认 8778，0 表示关闭
  --host-name <名字> 上报给面板的主机名，默认取 /etc/hostname；多机部署建议显式指定
  --interval <秒>    Collector 初始采样间隔（双层模式下随后由 Web 配置覆盖）
  --embedded         单进程模式：只起 Web（内嵌采集器），不启动独立 Collector
  --open             启动后尝试打开浏览器（有桌面环境时）
  --no-build         跳过自动构建，直接使用现有 jar
  -h, --help         显示本帮助

运行数据:
  PID 文件   .run/web.pid  .run/collector.pid
  日志       .run/logs/web.log  .run/logs/collector.log

示例:
  ./start-linux.sh
  ./start-linux.sh start --port 8799 --token mypass
  ./start-linux.sh status
  ./start-linux.sh stop
EOF
}

# ---------------------------------------------------------------- 参数解析
EXPLICIT=" "   # 记录命令行显式指定的变量，避免被上次运行的 meta 覆盖
mark() { EXPLICIT="$EXPLICIT$1 "; }
has_explicit() { [[ "$EXPLICIT" == *" $1 "* ]]; }

if (( $# > 0 )); then
  case "$1" in
    start|stop|restart|status) ACTION="$1"; shift ;;
  esac
fi

while (( $# > 0 )); do
  case "$1" in
    --host)        HOST="${2:?--host 缺少参数}"; mark HOST; shift 2 ;;
    --host=*)      HOST="${1#*=}"; mark HOST; shift ;;
    --port)        PORT="${2:?--port 缺少参数}"; mark PORT; shift 2 ;;
    --port=*)      PORT="${1#*=}"; mark PORT; shift ;;
    --token)       TOKEN="${2:?--token 缺少参数}"; mark TOKEN; shift 2 ;;
    --token=*)     TOKEN="${1#*=}"; mark TOKEN; shift ;;
    --config)      CONFIG="${2:?--config 缺少参数}"; mark CONFIG; shift 2 ;;
    --config=*)    CONFIG="${1#*=}"; mark CONFIG; shift ;;
    --agent-port)  AGENT_PORT="${2:?--agent-port 缺少参数}"; mark AGENT_PORT; shift 2 ;;
    --agent-port=*) AGENT_PORT="${1#*=}"; mark AGENT_PORT; shift ;;
    --host-name)   HOST_NAME="${2:?--host-name 缺少参数}"; mark HOST_NAME; shift 2 ;;
    --host-name=*) HOST_NAME="${1#*=}"; mark HOST_NAME; shift ;;
    --interval)    INTERVAL="${2:?--interval 缺少参数}"; mark INTERVAL; shift 2 ;;
    --interval=*)  INTERVAL="${1#*=}"; mark INTERVAL; shift ;;
    --embedded)    EMBEDDED=1; mark EMBEDDED; shift ;;
    --open)        OPEN=1; shift ;;
    --no-build)    NO_BUILD=1; shift ;;
    -h|--help)     usage; exit 0 ;;
    *)             die "未知参数: $1（用 --help 查看用法）" ;;
  esac
done

# 载入上次运行的实际参数（命令行显式指定的优先）。stop/status/restart 因此
# 能沿用非默认端口与 token，不必每次重复输入。
load_meta() {
  [[ -f "$META" ]] || return 0
  local k v
  while IFS='=' read -r k v || [[ -n "$k" ]]; do
    case "$k" in
      HOST)       has_explicit HOST       || HOST="$v" ;;
      PORT)       has_explicit PORT       || PORT="$v" ;;
      TOKEN)      has_explicit TOKEN      || TOKEN="$v" ;;
      CONFIG)     has_explicit CONFIG     || CONFIG="$v" ;;
      AGENT_PORT) has_explicit AGENT_PORT || AGENT_PORT="$v" ;;
      HOST_NAME)  has_explicit HOST_NAME  || HOST_NAME="$v" ;;
      INTERVAL)   has_explicit INTERVAL   || INTERVAL="$v" ;;
      EMBEDDED)   has_explicit EMBEDDED   || EMBEDDED="$v" ;;
    esac
  done < "$META"
}

save_meta() {
  mkdir -p "$RUN_DIR"
  {
    printf 'HOST=%s\n' "$HOST"
    printf 'PORT=%s\n' "$PORT"
    printf 'TOKEN=%s\n' "$TOKEN"
    printf 'CONFIG=%s\n' "$CONFIG"
    printf 'AGENT_PORT=%s\n' "$AGENT_PORT"
    printf 'HOST_NAME=%s\n' "$HOST_NAME"
    printf 'INTERVAL=%s\n' "$INTERVAL"
    printf 'EMBEDDED=%s\n' "$EMBEDDED"
  } > "$META"
}

load_meta

# ---------------------------------------------------------------- JDK / Maven
java_major_ok() {
  local bin="$1" ver major
  [[ -x "$bin" ]] || return 1
  ver="$("$bin" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}')" || return 1
  [[ -n "$ver" ]] || return 1
  major="${ver%%.*}"
  if [[ "$major" == "1" ]]; then
    major="${ver#*.}"
    major="${major%%.*}"
  fi
  [[ "$major" =~ ^[0-9]+$ ]] || return 1
  (( major >= 8 )) || return 1
  return 0
}

find_java() {
  local d p
  if [[ -n "${PULSE_JAVA_HOME:-}" ]] && java_major_ok "$PULSE_JAVA_HOME/bin/java"; then
    printf '%s\n' "$PULSE_JAVA_HOME/bin/java"; return 0
  fi
  if [[ -n "${JAVA_HOME:-}" ]] && java_major_ok "$JAVA_HOME/bin/java"; then
    printf '%s\n' "$JAVA_HOME/bin/java"; return 0
  fi
  for d in \
    /usr/lib/jvm/java-8* \
    /usr/lib/jvm/jdk-8* \
    /usr/lib/jvm/jdk1.8* \
    /usr/lib/jvm/openjdk-8* \
    /usr/lib/jvm/temurin-8* \
    /opt/java/jdk-8* \
    /opt/java/jdk1.8* \
    /opt/jdk-8* \
    "$HOME/.jdks"/jdk-8* \
    "$HOME/.sdkman/candidates/java"/8*; do
    [[ -x "$d/bin/java" ]] || continue
    if java_major_ok "$d/bin/java"; then printf '%s\n' "$d/bin/java"; return 0; fi
  done
  if command -v java >/dev/null 2>&1; then
    while IFS= read -r p; do
      [[ -n "$p" ]] || continue
      if java_major_ok "$p"; then printf '%s\n' "$p"; return 0; fi
    done < <(type -a -P java 2>/dev/null || command -v java)
  fi
  return 1
}

find_maven() {
  if command -v mvn >/dev/null 2>&1; then
    command -v mvn; return 0
  fi
  if [[ -x "$HOME/.workbuddy/tools/apache-maven-3.9.9/bin/mvn" ]]; then
    printf '%s\n' "$HOME/.workbuddy/tools/apache-maven-3.9.9/bin/mvn"; return 0
  fi
  return 1
}

ensure_jars() {
  local need_collector=1
  (( EMBEDDED == 1 )) && need_collector=0

  if (( NO_BUILD == 1 )); then
    [[ -f "$WEB_JAR" ]] || die "缺少 $WEB_JAR（已指定 --no-build）"
    if (( need_collector == 1 )); then
      [[ -f "$COLLECTOR_JAR" ]] || die "缺少 $COLLECTOR_JAR（已指定 --no-build）"
    fi
    return 0
  fi

  if [[ ! -f "$WEB_JAR" ]] || { (( need_collector == 1 )) && [[ ! -f "$COLLECTOR_JAR" ]]; }; then
    local mvn
    mvn="$(find_maven || true)"
    [[ -n "$mvn" ]] || die "未找到 Maven，请先安装或运行 mvn -DskipTests package"
    info "[2/4] jar 缺失，自动构建中 ..."
    "$mvn" -B -DskipTests -f "$ROOT/pom.xml" package
  fi

  [[ -f "$WEB_JAR" ]] || die "构建后仍缺少 $WEB_JAR"
  if (( need_collector == 1 )); then
    [[ -f "$COLLECTOR_JAR" ]] || die "构建后仍缺少 $COLLECTOR_JAR"
  fi
}

# ---------------------------------------------------------------- 进程管理
read_pid() { [[ -f "$1" ]] && cat "$1" || printf ''; }
write_pid() { printf '%s' "$1" > "$2"; }
pid_alive() { [[ -n "$1" ]] && kill -0 "$1" 2>/dev/null; }

start_one() {
  local name="$1" pf="$2" log="$3" pid
  shift 3
  pid="$(read_pid "$pf")"
  if pid_alive "$pid"; then
    warn "$name 已在运行 (PID $pid)，跳过"
    return 0
  fi
  mkdir -p "$LOG_DIR"
  nohup "$@" >>"$log" 2>&1 &
  pid=$!
  write_pid "$pid" "$pf"
  info "     $name 已启动 (PID $pid)"
  info "     日志: $log"
}

stop_one() {
  local name="$1" pf="$2" pid i
  pid="$(read_pid "$pf")"
  if [[ -z "$pid" ]]; then
    info "  $name 未运行（无 PID 文件）"
    return 0
  fi
  if ! pid_alive "$pid"; then
    info "  $name 已停止（清理陈旧 PID）"
    rm -f "$pf"
    return 0
  fi
  info "  停止 $name (PID $pid) ..."
  kill -TERM "$pid" 2>/dev/null || true
  for ((i = 0; i < 50; i++)); do
    if ! pid_alive "$pid"; then
      rm -f "$pf"
      info "  $name 已停止"
      return 0
    fi
    sleep 0.2
  done
  warn "$name 未响应 TERM，发送 KILL"
  kill -KILL "$pid" 2>/dev/null || true
  rm -f "$pf"
}

status_one() {
  local name="$1" pf="$2" pid
  pid="$(read_pid "$pf")"
  if pid_alive "$pid"; then
    printf '  %-16s 运行中  PID=%s\n' "$name" "$pid"
  else
    printf '  %-16s 未运行\n' "$name"
  fi
}

port_open() {
  local h="$1" p="$2"
  (exec 3<>"/dev/tcp/$h/$p") 2>/dev/null && { exec 3<&- 3>&- 2>/dev/null; return 0; } || return 1
}

wait_ready() {
  local h="$1" p="$2" i
  local -a curl_args=(-sS --max-time 1 -o /dev/null)
  if [[ -n "$TOKEN" ]]; then curl_args+=(-H "x-token: $TOKEN"); fi
  for ((i = 0; i < 100; i++)); do
    # 纯 TCP 探测优先，不受 token / 401 影响
    if port_open "127.0.0.1" "$p"; then return 0; fi
    if command -v curl >/dev/null 2>&1; then
      curl "${curl_args[@]}" "http://127.0.0.1:$p/api/health" >/dev/null 2>&1 && return 0
    fi
    sleep 0.2
  done
  return 1
}

do_stop() {
  info "[1/1] 停止 Pulse ..."
  # 先停 Collector，避免它继续向已关闭的 Web 推送
  stop_one "pulse-collector" "$COLLECTOR_PID"
  stop_one "pulse-web" "$WEB_PID"
}

do_status() {
  info "Pulse 运行状态:"
  status_one "pulse-web" "$WEB_PID"
  status_one "pulse-collector" "$COLLECTOR_PID"
  local pid
  pid="$(read_pid "$WEB_PID")"
  if pid_alive "$pid" && command -v curl >/dev/null 2>&1; then
    local health
    health="$(curl -fsS --max-time 2 -H "x-token: $TOKEN" "http://127.0.0.1:$PORT/api/health" 2>/dev/null || true)"
    if [[ -n "$health" ]]; then
      info "  健康: $health"
    else
      warn "Web 进程存活但 /api/health 无响应（端口 ${PORT}；若已设 token 请确认一致）"
    fi
  fi
  info "  面板: http://127.0.0.1:$PORT"
  info "  日志: $LOG_DIR"
}

do_start() {
  info "[1/4] 查找 JDK 8+ ..."
  local java
  java="$(find_java || true)"
  [[ -n "$java" ]] || die "未找到 JDK 8+，请安装 JDK 8 或设置 PULSE_JAVA_HOME / JAVA_HOME"
  info "     Found: $java"
  local java_real
  java_real="$(readlink -f "$java" 2>/dev/null || printf '%s' "$java")"
  export JAVA_HOME="$(dirname "$(dirname "$java_real")")"

  ensure_jars
  info "[3/4] jar 就绪"
  save_meta

  local web_cmd=("$java" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
    -jar "$WEB_JAR" --host "$HOST" --port "$PORT" --config "$CONFIG")
  [[ -n "$TOKEN" ]] && web_cmd+=(--token "$TOKEN")
  [[ -n "$HOST_NAME" ]] && web_cmd+=(--host-name "$HOST_NAME")
  (( EMBEDDED == 1 )) && web_cmd+=(--embedded)
  (( OPEN == 1 )) && web_cmd+=(--open)

  if [[ "$(id -u 2>/dev/null || printf '0')" != "0" ]]; then
    warn "当前不是 root：只能读到自己账户进程的 /proc/<pid>/fd 与 exe 软链，"
    warn "  面板里其他账户服务的「端口 / 路径」会是空的；需要全量请用 sudo 运行。"
  fi

  info "[4/4] 启动中 ..."
  start_one "pulse-web" "$WEB_PID" "$WEB_LOG" "${web_cmd[@]}"

  if (( EMBEDDED == 0 )); then
    local col_cmd=("$java" -Dfile.encoding=UTF-8 -jar "$COLLECTOR_JAR"
      --push-to "http://127.0.0.1:$PORT" --agent-port "$AGENT_PORT")
    [[ -n "$TOKEN" ]] && col_cmd+=(--token "$TOKEN")
    [[ -n "$HOST_NAME" ]] && col_cmd+=(--host-name "$HOST_NAME")
    [[ -n "$INTERVAL" ]] && col_cmd+=(--interval "$INTERVAL")
    start_one "pulse-collector" "$COLLECTOR_PID" "$COLLECTOR_LOG" "${col_cmd[@]}"
  fi

  if wait_ready "$HOST" "$PORT"; then
    local shown="$HOST"
    [[ "$shown" == "0.0.0.0" || "$shown" == "::" ]] && shown="127.0.0.1"
    info ""
    info "一键启动完成。"
    info "  模式: $( (( EMBEDDED == 1 )) && printf '单进程（Web 内嵌采集器）' || printf '双层分离（Web + Collector）' )"
    info "  面板: http://$shown:$PORT"
    [[ -n "$TOKEN" ]] && info "  口令: 已启用（/api/* 需 x-token 或 ?token=）"
    info "  管理: ./start-linux.sh status | stop | restart"
  else
    warn "Web 在 20 秒内未就绪，请检查日志: $WEB_LOG"
  fi
}

case "$ACTION" in
  start)   do_start ;;
  stop)    do_stop ;;
  restart) do_stop; do_start ;;
  status)  do_status ;;
  *)       die "未知子命令: $ACTION" ;;
esac
