#!/usr/bin/env bash
# Quick-Deploy 应用启停脚本：start / stop / restart / status
# 目录约定与服务内置托管模式一致：PID 写 run/app.pid，日志写 logs/app.log。
set -uo pipefail

SCRIPT_PATH="$(readlink -f "${BASH_SOURCE[0]}" 2>/dev/null || echo "${BASH_SOURCE[0]}")"
APP_HOME="$(cd "$(dirname "$SCRIPT_PATH")" && pwd)"

# 可选覆盖：把 JAVA_BIN / JVM_OPTS / APP_ARGS / SERVER_PORT / JAR / STOP_TIMEOUT 写进同目录 start.env
[ -f "$APP_HOME/start.env" ] && . "$APP_HOME/start.env"

JAVA_BIN="${JAVA_BIN:-java}"
JVM_OPTS="${JVM_OPTS:--Xms256m -Xmx512m}"
APP_ARGS="${APP_ARGS:-}"
SERVER_PORT="${SERVER_PORT:-9090}"
STOP_TIMEOUT="${STOP_TIMEOUT:-15}"
STARTUP_VERIFY="${STARTUP_VERIFY:-8}"

RUN_DIR="$APP_HOME/run"
LOG_DIR="$APP_HOME/logs"
PID_FILE="$RUN_DIR/app.pid"
LOG_FILE="$LOG_DIR/app.log"

resolve_jar() {
    [ -n "${JAR:-}" ] && { echo "$JAR"; return 0; }
    local dir cand
    # 依次匹配：部署机布局(jar 与脚本同目录) -> 源码构建布局(target/) -> quick-deploy 部署布局(releases/*/)
    for dir in "$APP_HOME" "$APP_HOME/target"; do
        cand=$(ls -1t "$dir"/quick-deploy-*.jar 2>/dev/null | grep -vE -- '-sources\.jar$|\.original$' | head -n1)
        [ -n "$cand" ] && { echo "$cand"; return 0; }
    done
    cand=$(ls -1t "$APP_HOME"/releases/*/quick-deploy-*.jar 2>/dev/null | grep -vE -- '-sources\.jar$|\.original$' | head -n1)
    [ -n "$cand" ] && { echo "$cand"; return 0; }
    return 1
}

pid_alive() { [ -n "${1:-}" ] && kill -0 "$1" 2>/dev/null; }
read_pid()  { [ -f "$PID_FILE" ] && tr -d '[:space:]' < "$PID_FILE" 2>/dev/null; }

http_up() {
    command -v curl >/dev/null 2>&1 || return 2
    local code
    code=$(curl -s -o /dev/null -m 3 -w '%{http_code}' "http://127.0.0.1:$SERVER_PORT/" 2>/dev/null)
    [ -n "$code" ] && [ "$code" != "000" ]
}

do_start() {
    local cur jar pid i
    cur="$(read_pid)"
    if pid_alive "$cur"; then
        echo "已在运行 (pid=$cur)，无需重复启动。"; return 0
    fi
    jar="$(resolve_jar)" || { echo "[FATAL] 找不到可执行 jar，请设置 JAR=/path/to/quick-deploy-x.y.z.jar"; exit 1; }
    { [ -x "$JAVA_BIN" ] || command -v "$JAVA_BIN" >/dev/null 2>&1; } \
        || { echo "[FATAL] 找不到 java：$JAVA_BIN（用 JAVA_BIN 或 start.env 指定，如 /usr/local/jdk17/bin/java）"; exit 1; }
    mkdir -p "$RUN_DIR" "$LOG_DIR"

    local port_arg=""
    [ -n "$SERVER_PORT" ] && [[ "$APP_ARGS" != *"--server.port"* ]] && port_arg="--server.port=$SERVER_PORT"

    echo "启动 [$jar]"
    echo "  java=$JAVA_BIN  jvmOpts=$JVM_OPTS  appArgs=$APP_ARGS $port_arg"
    echo "  log=$LOG_FILE  pid=$PID_FILE"
    {
        echo "========================================================================"
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] manual start on $(hostname)"
    } >> "$LOG_FILE"

    # 必须 cd 到 APP_HOME：application.yml 里 workspace-root=./workspaces 是相对 CWD 的，
    # 不 cd 会让 workspaces/ 落到调用者所在目录而非部署目录。
    ( cd "$APP_HOME" && exec nohup "$JAVA_BIN" $JVM_OPTS -jar "$jar" $APP_ARGS $port_arg </dev/null >>"$LOG_FILE" 2>&1 ) &
    pid=$!
    echo "$pid" > "$PID_FILE"

    for ((i = 0; i < STARTUP_VERIFY; i++)); do
        if ! pid_alive "$pid"; then
            echo "[FATAL] 进程启动后立即退出，$LOG_FILE 末尾："
            tail -n 30 "$LOG_FILE"
            rm -f "$PID_FILE"
            exit 1
        fi
        sleep 1
    done

    if [ -n "$SERVER_PORT" ]; then
        for ((i = 0; i < 30; i++)); do
            http_up && { echo "已启动并就绪 (pid=$pid, 端口 $SERVER_PORT)。"; return 0; }
            [ "$?" = 2 ] && break   # 无 curl，跳过 HTTP 探测
            pid_alive "$pid" || break
            sleep 1
        done
    fi
    echo "已启动 (pid=$pid)。日志：tail -f $LOG_FILE"
}

do_stop() {
    local pid i
    pid="$(read_pid)"
    if ! pid_alive "$pid"; then
        echo "未在运行。"; rm -f "$PID_FILE"; return 0
    fi
    echo "优雅停止 pid=$pid (kill -15) ..."
    kill -15 "$pid" 2>/dev/null
    for ((i = 0; i < STOP_TIMEOUT; i++)); do
        pid_alive "$pid" || { echo "已停止。"; rm -f "$PID_FILE"; return 0; }
        sleep 1
    done
    echo "优雅停机超时(${STOP_TIMEOUT}s)，强制 kill -9"
    kill -9 "$pid" 2>/dev/null
    sleep 1
    pid_alive "$pid" && { echo "[FATAL] pid=$pid 仍存活，请人工检查"; exit 1; }
    echo "已停止。"; rm -f "$PID_FILE"
}

do_status() {
    local pid
    pid="$(read_pid)"
    if pid_alive "$pid"; then
        echo "运行中 (pid=$pid)"
        ps -o pid=,etime=,args= -p "$pid" 2>/dev/null | sed 's/^/  /'
        http_up && echo "  HTTP: 端口 $SERVER_PORT 已响应"
    else
        echo "未运行。"
    fi
}

case "${1:-start}" in
    start)   do_start ;;
    stop)    do_stop ;;
    restart) do_stop; do_start ;;
    status)  do_status ;;
    *) echo "用法: $0 {start|stop|restart|status}"; exit 2 ;;
esac
