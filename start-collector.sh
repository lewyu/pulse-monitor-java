#!/usr/bin/env bash
# Pulse 采集器 Linux 一键脚本（只启动 pulse-collector，适用于「Web 在别处」的被监控机）
#
# 与其它脚本的分工：
#   start-linux.sh    —— 单机一体化：Web + Collector 两层都拉起来（Web 在本机时用它）
#   start-collector.sh—— 本脚本，只跑采集器，把数据推给远端 Web（被监控的每台机器各跑一份）
#   start.sh          —— 前台单进程（Web 内嵌采集器），适合快速体验
#
# 无需 root、无需 systemd；PID 与日志落在 .run/ 目录，可与 start-linux.sh 共用。
#
# 用法:
#   ./start-collector.sh --push-to http://10.0.0.5:8777 --token secret --host-name web-01
#   ./start-collector.sh                    后台启动（默认推本机 127.0.0.1:8777）
#   ./start-collector.sh status             查看状态 + 诊断端点探活
#   ./start-collector.sh stop               停止
#   ./start-collector.sh restart            重启
#   ./start-collector.sh once               前台采一次并打印 JSON（排查用，不推送）
#   ./start-collector.sh --help             查看全部选项
#
# 亦可用环境变量设默认值：PULSE_PUSH_TO / PULSE_TOKEN / PULSE_HOST_NAME /
# PULSE_AGENT_PORT / PULSE_AGENT_HOST / PULSE_INTERVAL / PULSE_JAVA_HOME
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUN_DIR="$ROOT/.run"
LOG_DIR="$RUN_DIR/logs"
# 与 start-linux.sh 共用同一个 PID 文件：同一台机器只允许跑一个采集器，
# 否则 8778 会撞端口，面板里两台「同名主机」还会互相覆盖。
PID_FILE="$RUN_DIR/collector.pid"
META="$RUN_DIR/collector.env"
LOG="$LOG_DIR/collector.log"

# 默认值（环境变量可覆盖，命令行参数优先级最高）
PUSH_TO="${PULSE_PUSH_TO:-http://127.0.0.1:8777}"
TOKEN="${PULSE_TOKEN:-}"
HOST_NAME="${PULSE_HOST_NAME:-}"
AGENT_PORT="${PULSE_AGENT_PORT:-8778}"
AGENT_HOST="${PULSE_AGENT_HOST:-0.0.0.0}"
INTERVAL="${PULSE_INTERVAL:-}"
NO_BUILD=0
ACTION="start"
JAR=""

info() { printf '%s\n' "$*"; }
# 过程信息走 stderr：`once` 的 stdout 必须是纯 JSON，才能直接管道给 python3 -m json.tool
note() { printf '%s\n' "$*" >&2; }
warn() { printf '[!] %s\n' "$*" >&2; }
die() { printf '[x] %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<'EOF'
Pulse 采集器一键脚本（Linux）

用法: ./start-collector.sh [start|stop|restart|status|once] [选项]

子命令（默认 start）:
  start       后台启动采集器
  stop        停止
  restart     重启
  status      查看运行状态（PID / 诊断端点 / 最近日志）
  once        前台采一次并打印 JSON，不推送（排查采集本身是否正常）

选项:
  --push-to <url>   Web 层地址，默认 http://127.0.0.1:8777（跨机必填，如 http://10.0.0.5:8777）
  --token <口令>    与 Web 的 PULSE_TOKEN 一致；不一致时 /api/ingest 会 401
  --host-name <名>  上报给面板的主机名，默认取 /etc/hostname；多机部署建议显式指定且唯一
  --agent-port <n>  本机诊断端口，默认 8778；0 表示关闭（Web 的「进程明细」会失效）
  --agent-host <ip> 诊断端点绑定地址，默认 0.0.0.0（Web 要回连 /detail）；只本机用可设 127.0.0.1
  --interval <秒>   初始采样间隔，默认 2；推模式下 15 秒内会被 Web 配置覆盖
  --no-build        跳过自动构建，直接使用现有 jar
  -h, --help        显示本帮助

运行数据:
  PID   .run/collector.pid（与 start-linux.sh 共用）
  日志  .run/logs/collector.log

示例:
  ./start-collector.sh --push-to http://10.0.0.5:8777 --token mypass --host-name web-01
  ./start-collector.sh status
  ./start-collector.sh once | python3 -m json.tool | head -40
EOF
}

# ---------------------------------------------------------------- 参数解析
EXPLICIT=" "
mark() { EXPLICIT="$EXPLICIT$1 "; }
has_explicit() { [[ "$EXPLICIT" == *" $1 "* ]]; }

if (( $# > 0 )); then
  case "$1" in
    start|stop|restart|status|once) ACTION="$1"; shift ;;
  esac
fi

while (( $# > 0 )); do
  case "$1" in
    --push-to)     PUSH_TO="${2:?--push-to 缺少参数}"; mark PUSH_TO; shift 2 ;;
    --push-to=*)   PUSH_TO="${1#*=}"; mark PUSH_TO; shift ;;
    --token)       TOKEN="${2:?--token 缺少参数}"; mark TOKEN; shift 2 ;;
    --token=*)     TOKEN="${1#*=}"; mark TOKEN; shift ;;
    --host-name)   HOST_NAME="${2:?--host-name 缺少参数}"; mark HOST_NAME; shift 2 ;;
    --host-name=*) HOST_NAME="${1#*=}"; mark HOST_NAME; shift ;;
    --agent-port)  AGENT_PORT="${2:?--agent-port 缺少参数}"; mark AGENT_PORT; shift 2 ;;
    --agent-port=*) AGENT_PORT="${1#*=}"; mark AGENT_PORT; shift ;;
    --agent-host)  AGENT_HOST="${2:?--agent-host 缺少参数}"; mark AGENT_HOST; shift 2 ;;
    --agent-host=*) AGENT_HOST="${1#*=}"; mark AGENT_HOST; shift ;;
    --interval)    INTERVAL="${2:?--interval 缺少参数}"; mark INTERVAL; shift 2 ;;
    --interval=*)  INTERVAL="${1#*=}"; mark INTERVAL; shift ;;
    --no-build)    NO_BUILD=1; shift ;;
    -h|--help)     usage; exit 0 ;;
    *)             die "未知参数: $1（用 --help 查看用法）" ;;
  esac
done

# 载入上次运行的实际参数（命令行显式指定的优先），stop/status 因此不必重复输入
load_meta() {
  [[ -f "$META" ]] || return 0
  local k v
  while IFS='=' read -r k v || [[ -n "$k" ]]; do
    case "$k" in
      PUSH_TO)    has_explicit PUSH_TO    || PUSH_TO="$v" ;;
      TOKEN)      has_explicit TOKEN      || TOKEN="$v" ;;
      HOST_NAME)  has_explicit HOST_NAME  || HOST_NAME="$v" ;;
      AGENT_PORT) has_explicit AGENT_PORT || AGENT_PORT="$v" ;;
      AGENT_HOST) has_explicit AGENT_HOST || AGENT_HOST="$v" ;;
      INTERVAL)   has_explicit INTERVAL   || INTERVAL="$v" ;;
    esac
  done < "$META"
}

save_meta() {
  mkdir -p "$RUN_DIR"
  umask 077
  {
    printf 'PUSH_TO=%s\n' "$PUSH_TO"
    printf 'TOKEN=%s\n' "$TOKEN"
    printf 'HOST_NAME=%s\n' "$HOST_NAME"
    printf 'AGENT_PORT=%s\n' "$AGENT_PORT"
    printf 'AGENT_HOST=%s\n' "$AGENT_HOST"
    printf 'INTERVAL=%s\n' "$INTERVAL"
  } > "$META"
  chmod 600 "$META" 2>/dev/null || true
}

load_meta

# ---------------------------------------------------------------- JDK / jar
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
    /usr/lib/jvm/java-1[1-9]* \
    /usr/lib/jvm/java-2[0-9]* \
    /opt/java/* \
    /opt/jdk* \
    "$HOME/.jdks"/* \
    "$HOME/.sdkman/candidates/java"/*; do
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

# 支持三种放法：仓库内构建产物、脚本同目录、纯 jar 部署（只拷 jar + 本脚本）
find_jar() {
  local c
  for c in "$ROOT/pulse-collector/target/pulse-collector.jar" \
           "$ROOT/pulse-collector.jar"; do
    [[ -f "$c" ]] && { printf '%s\n' "$c"; return 0; }
  done
  for c in "$ROOT/pulse-collector/target"/pulse-collector-*.jar \
           "$ROOT"/pulse-collector*.jar; do
    [[ -f "$c" ]] || continue
    case "$c" in *original-*|*-sources.jar|*-javadoc.jar) continue ;; esac
    printf '%s\n' "$c"; return 0
  done
  return 1
}

ensure_jar() {
  if JAR="$(find_jar)"; then
    note "      jar: $JAR"
    return 0
  fi
  if (( NO_BUILD == 1 )); then
    die "未找到 pulse-collector.jar（已指定 --no-build）。放到 $ROOT/pulse-collector.jar 或 $ROOT/pulse-collector/target/"
  fi
  [[ -f "$ROOT/pom.xml" ]] || die "未找到 pulse-collector.jar，且当前目录不是源码仓库：把 jar 放到 $ROOT/pulse-collector.jar 再运行"
  local mvn
  mvn="$(find_maven || true)"
  [[ -n "$mvn" ]] || die "未找到 Maven；请先 mvn -pl pulse-collector -am -DskipTests package，或直接拷 jar 过来"
  note "      jar 缺失，自动构建 pulse-collector ..."
  "$mvn" -B -q -DskipTests -f "$ROOT/pom.xml" -pl pulse-collector -am package >&2
  JAR="$(find_jar || true)"
  [[ -n "$JAR" ]] || die "构建后仍找不到 pulse-collector.jar"
  note "      jar: $JAR"
}

# ---------------------------------------------------------------- 进程管理
read_pid() { [[ -f "$1" ]] && cat "$1" || printf ''; }
pid_alive() { [[ -n "$1" ]] && kill -0 "$1" 2>/dev/null; }

port_open() {
  local h="$1" p="$2"
  (exec 3<>"/dev/tcp/$h/$p") 2>/dev/null && { exec 3<&- 3>&- 2>/dev/null; return 0; } || return 1
}

# Web 是否可达（curl 不在就当未知，直接返回失败，调用方会区别处理）
web_health() {
  command -v curl >/dev/null 2>&1 || return 1
  local args=(-fsS --max-time 2 -o /dev/null)
  [[ -n "$TOKEN" ]] && args+=(-H "x-token: $TOKEN")
  curl "${args[@]}" "$PUSH_TO/api/health" >/dev/null 2>&1
}

do_stop() {
  local pid
  pid="$(read_pid "$PID_FILE")"
  if [[ -z "$pid" ]]; then
    info "  采集器未运行（无 PID 文件）"
    return 0
  fi
  if ! pid_alive "$pid"; then
    info "  采集器已停止（清理陈旧 PID）"
    rm -f "$PID_FILE"
    return 0
  fi
  info "  停止 pulse-collector (PID $pid) ..."
  kill -TERM "$pid" 2>/dev/null || true
  local i
  for ((i = 0; i < 50; i++)); do
    if ! pid_alive "$pid"; then
      rm -f "$PID_FILE"
      info "  已停止"
      return 0
    fi
    sleep 0.2
  done
  warn "未响应 TERM，发送 KILL"
  kill -KILL "$pid" 2>/dev/null || true
  rm -f "$PID_FILE"
}

do_status() {
  local pid
  pid="$(read_pid "$PID_FILE")"
  info "Pulse 采集器状态:"
  if pid_alive "$pid"; then
    printf '  %-16s 运行中  PID=%s\n' "pulse-collector" "$pid"
  else
    printf '  %-16s 未运行\n' "pulse-collector"
  fi
  info "  推送目标: $PUSH_TO"
  info "  主机名:   ${HOST_NAME:-（采集器自取 /etc/hostname）}"
  if [[ "$AGENT_PORT" != "0" ]] && port_open "127.0.0.1" "$AGENT_PORT"; then
    info "  诊断端点: http://127.0.0.1:$AGENT_PORT/snapshot 可用"
  elif [[ "$AGENT_PORT" != "0" ]]; then
    warn "诊断端点 127.0.0.1:$AGENT_PORT 不通（--agent-port 0 表示本来就没开）"
  fi
  if web_health; then
    info "  Web 连通: $PUSH_TO/api/health OK"
  elif command -v curl >/dev/null 2>&1; then
    warn "Web 暂不可达：$PUSH_TO（采集器会持续重试，恢复了会自动接上）"
  else
    info "  Web 连通: 未安装 curl，跳过检查"
  fi
  if [[ -f "$LOG" ]]; then
    info "  最近日志（$LOG）:"
    tail -n 3 "$LOG" | sed 's/^/    /'
  fi
}

do_once() {
  local java
  java="$(find_java || true)"
  [[ -n "$java" ]] || die "未找到 JDK 8+，请安装或设置 PULSE_JAVA_HOME / JAVA_HOME"
  ensure_jar
  local args=(--once)
  [[ -n "$HOST_NAME" ]] && args+=(--host-name "$HOST_NAME")
  [[ -n "$INTERVAL" ]] && args+=(--interval "$INTERVAL")
  "$java" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -jar "$JAR" "${args[@]}"
}

do_start() {
  info "[1/3] 查找 JDK 8+ ..."
  local java
  java="$(find_java || true)"
  [[ -n "$java" ]] || die "未找到 JDK 8+，请安装 JDK 8 或设置 PULSE_JAVA_HOME / JAVA_HOME"
  info "     Found: $java"

  info "[2/3] 准备 jar ..."
  ensure_jar
  save_meta

  local pid
  pid="$(read_pid "$PID_FILE")"
  if pid_alive "$pid"; then
    warn "采集器已在运行 (PID $pid)，跳过启动。要换参数请先 ./start-collector.sh stop"
    return 0
  fi

  if command -v curl >/dev/null 2>&1; then
    if web_health; then
      info "     Web 可达：$PUSH_TO"
    else
      warn "Web 暂不可达（$PUSH_TO）：采集器照常启动并持续重试，Web 起来后会自动接上"
    fi
  fi

  if [[ "$(id -u 2>/dev/null || printf '0')" != "0" ]]; then
    warn "当前不是 root：只能读到自己账户进程的 /proc/<pid>/fd 与 exe 软链，"
    warn "  面板里其他账户服务的「端口 / 路径」会是空的；需要全量请用 sudo 运行。"
  fi
  if [[ "$AGENT_PORT" != "0" && "$AGENT_HOST" != "127.0.0.1" && "$AGENT_HOST" != "localhost" ]]; then
    warn "诊断端点绑定 $AGENT_HOST:$AGENT_PORT 且无鉴权（/snapshot、/detail 会暴露进程命令行），"
    warn "  跨机访问请用防火墙限制来源，或改 --agent-host 127.0.0.1（此时 Web 的进程明细不可用）。"
  fi

  local cmd=("$java" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
    -jar "$JAR" --push-to "$PUSH_TO" --agent-port "$AGENT_PORT" --agent-host "$AGENT_HOST")
  [[ -n "$TOKEN" ]] && cmd+=(--token "$TOKEN")
  [[ -n "$HOST_NAME" ]] && cmd+=(--host-name "$HOST_NAME")
  [[ -n "$INTERVAL" ]] && cmd+=(--interval "$INTERVAL")

  info "[3/3] 启动中 ..."
  mkdir -p "$LOG_DIR"
  nohup "${cmd[@]}" >>"$LOG" 2>&1 &
  pid=$!
  printf '%s' "$pid" > "$PID_FILE"
  info "     pulse-collector 已启动 (PID $pid)"
  info "     日志: $LOG"

  # 就绪判断：优先看诊断端点，其次只看进程是否还活着（agent-port=0 时）
  local i ok=0
  if [[ "$AGENT_PORT" != "0" ]] && command -v curl >/dev/null 2>&1; then
    for ((i = 0; i < 50; i++)); do
      if ! pid_alive "$pid"; then break; fi
      if curl -fsS --max-time 1 -o /dev/null "http://127.0.0.1:$AGENT_PORT/snapshot" 2>/dev/null; then ok=1; break; fi
      sleep 0.2
    done
  else
    sleep 2
    pid_alive "$pid" && ok=1
  fi

  if (( ok == 1 )); then
    info ""
    info "采集器就绪。"
    info "  主机名: ${HOST_NAME:-（自动取 /etc/hostname）}"
    info "  推送:   $PUSH_TO"
    if [[ "$AGENT_PORT" != "0" ]]; then
      local show_host="$AGENT_HOST"
      [[ "$show_host" == "0.0.0.0" || "$show_host" == "::" ]] && show_host="127.0.0.1"
      info "  诊断:   http://$show_host:$AGENT_PORT/snapshot"
    fi
    info "  管理:   ./start-collector.sh status | stop | restart"
    if [[ "$TOKEN" == "" ]]; then
      warn "未设置 --token：若 Web 开了口令，/api/ingest 会被 401 拒绝，面板里这台机器永远不会出现数据"
    fi
  else
    warn "启动后 10 秒内没有就绪，最近日志："
    tail -n 15 "$LOG" 2>/dev/null | sed 's/^/    /' >&2 || true
    die "请检查上面的日志；常见原因：端口 $AGENT_PORT 被占用、JDK 版本不符、jar 与 JDK 不匹配"
  fi
}

case "$ACTION" in
  start)   do_start ;;
  stop)    do_stop ;;
  restart) do_stop; do_start ;;
  status)  do_status ;;
  once)    do_once ;;
  *)       die "未知子命令: $ACTION（start|stop|restart|status|once）" ;;
esac
