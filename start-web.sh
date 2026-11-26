#!/usr/bin/env bash
# Pulse Web —— 单进程模式（内置采集器）
set -euo pipefail
cd "$(dirname "$0")"

JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
JAR="pulse-web/target/pulse-web.jar"

if [[ ! -f "$JAR" ]]; then
  echo "[x] 未构建，请先执行： mvn -DskipTests package" >&2
  exit 1
fi

exec "$JAVA" -jar "$JAR" --embedded "$@"
