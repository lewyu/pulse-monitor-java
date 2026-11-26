#!/usr/bin/env bash
# Pulse one-click launcher for Linux / macOS / Git Bash
# Finds JDK 21+, builds the jar if missing, then starts pulse-web
# in embedded mode. Extra WebMain args are passed through, e.g.
#   ./start.sh --port 8799 --token abc
# Set PULSE_OPEN=1 to also open the dashboard via java.awt.Desktop.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="$ROOT/pulse-web/target/pulse-web.jar"
CONFIG="$ROOT/config.json"
JAVA=""
PORT=8777

info() { printf '%s\n' "$*"; }
die() { printf '[x] %s\n' "$*" >&2; exit 1; }

# Echo the version string only when the candidate is JDK 21+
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
  (( major >= 21 )) || return 1
  return 0
}

try_java() {
  if java_major_ok "$1"; then
    JAVA="$1"
    return 0
  fi
  return 1
}

info '[1/3] Looking for JDK 21+ ...'

if [[ -n "${JAVA_HOME:-}" ]]; then
  try_java "$JAVA_HOME/bin/java" || true
fi

if [[ -z "$JAVA" ]]; then
  for d in \
    /usr/lib/jvm/java-21* \
    /usr/lib/jvm/jdk-21* \
    /usr/lib/jvm/openjdk-21* \
    /usr/lib/jvm/temurin-21* \
    /opt/java/jdk-21* \
    /opt/jdk-21* \
    "$HOME/.jdks"/jdk-21* \
    "$HOME/.sdkman/candidates/java"/21*; do
    [[ -x "$d/bin/java" ]] || continue
    if try_java "$d/bin/java"; then break; fi
  done
fi

if [[ -z "$JAVA" ]] && command -v java >/dev/null 2>&1; then
  while IFS= read -r p; do
    [[ -n "$p" ]] || continue
    if try_java "$p"; then break; fi
  done < <(type -a -P java 2>/dev/null || command -v java)
fi

[[ -n "$JAVA" ]] || die 'JDK 21+ not found. Install JDK 21 or set JAVA_HOME, then retry.'
info "     Found: $JAVA"

# Let Maven and child processes use the same JDK.
JAVA_REAL="$(readlink -f "$JAVA" 2>/dev/null || printf '%s' "$JAVA")"
export JAVA_HOME="$(dirname "$(dirname "$JAVA_REAL")")"

info '[2/3] Checking jar ...'
if [[ ! -f "$JAR" ]]; then
  info '     Jar missing, building automatically ...'
  MVN=""
  if command -v mvn >/dev/null 2>&1; then
    MVN="$(command -v mvn)"
  elif [[ -x "$HOME/.workbuddy/tools/apache-maven-3.9.9/bin/mvn" ]]; then
    MVN="$HOME/.workbuddy/tools/apache-maven-3.9.9/bin/mvn"
  fi
  [[ -n "$MVN" ]] || die 'Maven not found. Install Maven or run mvn -DskipTests package first.'
  "$MVN" -B -DskipTests -f "$ROOT/pom.xml" package
fi
[[ -f "$JAR" ]] || die "Jar still missing after build: $JAR"
info "     Jar ready: $JAR"

# Pick up --port so the printed URL matches the actual listener.
args=("$@")
for ((i = 0; i < ${#args[@]}; i++)); do
  case "${args[$i]}" in
    --port)
      if (( i + 1 < ${#args[@]} )); then PORT="${args[$((i + 1))]}"; fi
      ;;
    --port=*) PORT="${args[$i]#--port=}" ;;
  esac
done

RUN_ARGS=(--embedded --config "$CONFIG")
if [[ "${PULSE_OPEN:-0}" == "1" ]]; then
  RUN_ARGS+=(--open)
fi

info '[3/3] Starting pulse-web (embedded collector) ...'
info "     Dashboard: http://127.0.0.1:$PORT"
info '     Press Ctrl+C to stop.'
info ''

exec "$JAVA" \
  -Dfile.encoding=UTF-8 \
  -Dstdout.encoding=UTF-8 \
  -Dstderr.encoding=UTF-8 \
  --enable-native-access=ALL-UNNAMED \
  -jar "$JAR" "${RUN_ARGS[@]}" "$@"
