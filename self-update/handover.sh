#!/usr/bin/env bash
#
# Quick-Deploy 自更新交接脚本（路线 A：零服务端改动）
#
# 由 quick-deploy 自身的 LOCAL 节点 customRestartCommand 触发，必须以 setsid 脱离
# quick-deploy 的进程树后启动，例如：
#
#   "customRestartCommand": "( setsid nohup bash /opt/apps/quick-deploy/handover.sh </dev/null >> /opt/apps/quick-deploy/logs/self-update.log 2>&1 & )"
#
# 外层的 ( ... & ) 不能省：服务端拼的是 `cd '{deployDir}' && {你的命令}`，若直接以 &
# 结尾，整个 `cd && setsid ...` AND 列表会被一起后台化，那个子 shell 仍持有服务端的
# stdout 管道并等待交接结束，导致本次部署的 HTTP 响应发不回来（进程随后被交接脚本停掉）。
# 用 ( ... & ) 或 { ... & } 把后台化限制在内层命令上，命令才会立刻返回。
#
# DeployService 在执行自定义重启命令前会注入并导出三个环境变量：
#   DEPLOY_DIR  部署根目录（{remoteDeployDir}）
#   BUILD_ID    本次要切换到的构建号
#   JAR_PATH    本次构建产物在目标节点上的绝对路径（releases/{BUILD_ID}/xxx.jar）
# 注意：此刻 run/current.build 已被服务端写成本次 BUILD_ID，因此「上一个版本」只能
# 从正在运行的旧进程命令行里取，不能读 current.build。
#
# 流程：等待 HTTP 响应发出 -> 优雅停旧 -> 起新 -> 健康探测 -> 失败自动回滚旧版本。
# 全过程写入 {DEPLOY_DIR}/logs/self-update.log，结果写入 {DEPLOY_DIR}/run/self-update.last。
#
# 可选覆盖（环境变量，或写在 {DEPLOY_DIR}/self-update.env 里）：
#   JAVA_BIN        java 可执行文件，默认 java（也可 /usr/local/jdk17/bin/java）
#   JVM_OPTS        JVM 参数；默认沿用旧进程的参数
#   APP_ARGS        应用参数；默认沿用旧进程的参数（含 --server.port）
#   SERVER_PORT     健康探测端口；默认从 APP_ARGS 的 --server.port 解析，再退回 9090
#   HANDOVER_DELAY  停旧前等待秒数，默认 3（留给 HTTP 响应返回）
#   STOP_TIMEOUT    优雅停机等待秒数，默认 20
#   HEALTH_TIMEOUT  新实例健康探测最长秒数，默认 60
#
set -uo pipefail

DEPLOY_DIR="${DEPLOY_DIR:-}"
BUILD_ID="${BUILD_ID:-}"
JAR_PATH="${JAR_PATH:-}"

die() {
    echo "[FATAL] $*" >&2
    exit 1
}

[ -n "$DEPLOY_DIR" ] || die "DEPLOY_DIR 未设置：本脚本应由 quick-deploy 的 customRestartCommand 触发"
[ -n "$BUILD_ID" ] || die "BUILD_ID 未设置"
[ -n "$JAR_PATH" ] || die "JAR_PATH 未设置"
[ -d "$DEPLOY_DIR" ] || die "部署目录不存在: $DEPLOY_DIR"

RUN_DIR="$DEPLOY_DIR/run"
LOG_DIR="$DEPLOY_DIR/logs"
PID_FILE="$RUN_DIR/app.pid"
BUILD_FILE="$RUN_DIR/current.build"
STATUS_FILE="$RUN_DIR/self-update.last"
APP_LOG="$LOG_DIR/app.log"
mkdir -p "$RUN_DIR" "$LOG_DIR" || die "无法创建 run / logs 目录"

# 直接运行本脚本时也能拿到完整日志
exec >>"$LOG_DIR/self-update.log" 2>&1

log() { echo "[$(date '+%Y-%m-%d %H:%M:%S')] $*"; }

# 同一部署目录同时只允许一次交接
exec 9>"$RUN_DIR/self-update.lock"
if command -v flock >/dev/null 2>&1; then
    flock -n 9 || die "已有自更新交接在执行中，本次跳过"
fi

if [ -f "$DEPLOY_DIR/self-update.env" ]; then
    # shellcheck disable=SC1091
    . "$DEPLOY_DIR/self-update.env"
fi

JAVA_BIN="${JAVA_BIN:-java}"
HANDOVER_DELAY="${HANDOVER_DELAY:-3}"
STOP_TIMEOUT="${STOP_TIMEOUT:-20}"
HEALTH_TIMEOUT="${HEALTH_TIMEOUT:-60}"

log "==================== SELF-UPDATE HANDOVER ===================="
log "deployDir=[$DEPLOY_DIR] targetBuild=[$BUILD_ID] jar=[$JAR_PATH] pid=$$"
[ -f "$JAR_PATH" ] || die "本次构建产物不存在: $JAR_PATH"

# ---------- 1. 定位正在运行的旧实例，并沿用它真实的启动参数 ----------
read_cmdline() {
    local pid="$1"
    if [ -r "/proc/$pid/cmdline" ]; then
        tr '\0' ' ' <"/proc/$pid/cmdline" | sed 's/[[:space:]]*$//'
    else
        ps -p "$pid" -o args= 2>/dev/null | sed 's/^[[:space:]]*//'
    fi
}

OLD_PID=""
OLD_ARGS=""
if [ -f "$PID_FILE" ]; then
    CANDIDATE=$(tr -d '[:space:]' <"$PID_FILE" 2>/dev/null)
    if [ -n "$CANDIDATE" ] && [ "$CANDIDATE" != "$$" ] && [ "$CANDIDATE" != "$PPID" ] \
        && kill -0 "$CANDIDATE" 2>/dev/null; then
        # PID 可能被系统复用，必须确认确实是本部署目录下的 java 进程才敢停
        CANDIDATE_ARGS=$(read_cmdline "$CANDIDATE")
        CANDIDATE_CMD=${CANDIDATE_ARGS%% *}
        if [[ "$CANDIDATE_CMD" == java || "$CANDIDATE_CMD" == */java ]] \
            && [[ "$CANDIDATE_ARGS" == *"$DEPLOY_DIR/"* ]] \
            && [[ "$CANDIDATE_ARGS" == *-jar* ]]; then
            OLD_PID="$CANDIDATE"
        else
            log "app.pid=[$CANDIDATE] 不是本部署目录的 java 进程，忽略（cmd=[$CANDIDATE_CMD]）"
        fi
    fi
fi
if [ -z "$OLD_PID" ]; then
    # 首次自更新时服务可能是手工 java -jar 起的，没有 app.pid，按部署目录反查
    # 只认 java 可执行文件，避免误伤命令行里恰好提到该目录/jar 的 shell 包装进程
    OLD_PID=$(ps -eo pid=,args= 2>/dev/null \
        | awk -v dir="$DEPLOY_DIR/" -v self="$$" -v parent="$PPID" \
            '$1 != self && $1 != parent && $2 ~ /(^|\/)java$/ \
             && index($0, dir) > 0 && index($0, "-jar") > 0 { print $1; exit }')
fi
if [ -n "$OLD_PID" ]; then
    OLD_ARGS=$(read_cmdline "$OLD_PID")
    log "旧实例 pid=[$OLD_PID] args=[$OLD_ARGS]"
else
    log "未发现运行中的旧实例，将直接启动新版本"
fi

# 从旧命令行拆出 -jar 前后的参数，保证新实例端口/参数与旧实例一致
OLD_JAR=""
DETECTED_JVM_OPTS=""
DETECTED_APP_ARGS=""
if [ -n "$OLD_ARGS" ] && [ "$OLD_ARGS" != "${OLD_ARGS/ -jar /}" ]; then
    JVM_PART="${OLD_ARGS%% -jar *}"
    REST="${OLD_ARGS#* -jar }"
    OLD_JAR="${REST%% *}"
    DETECTED_APP_ARGS="${REST#"$OLD_JAR"}"
    DETECTED_APP_ARGS="${DETECTED_APP_ARGS# }"
    DETECTED_JVM_OPTS="${JVM_PART#* }"
    [ "$DETECTED_JVM_OPTS" = "$JVM_PART" ] && DETECTED_JVM_OPTS=""
fi

JVM_OPTS="${JVM_OPTS:-$DETECTED_JVM_OPTS}"
APP_ARGS="${APP_ARGS:-$DETECTED_APP_ARGS}"
if [ -z "${SERVER_PORT:-}" ]; then
    SERVER_PORT=$(printf '%s' "$APP_ARGS" | grep -oE -- '--server\.port=[0-9]+' | tail -n 1 | cut -d= -f2)
    [ -n "$SERVER_PORT" ] || SERVER_PORT=9090
fi
OLD_BUILD=""
if [ -n "$OLD_JAR" ]; then
    OLD_BUILD=$(printf '%s' "$OLD_JAR" | grep -oE 'releases/[^/]+/' | tail -n 1 | cut -d/ -f2)
fi
log "启动参数 java=[$JAVA_BIN] jvmOpts=[$JVM_OPTS] appArgs=[$APP_ARGS] healthPort=[$SERVER_PORT]"
log "回滚版本 jar=[$OLD_JAR] build=[$OLD_BUILD]"

# ---------- 2. 工具函数 ----------
alive() { [ -n "${1:-}" ] && kill -0 "$1" 2>/dev/null; }

http_up() {
    # 无 actuator：只要 Tomcat 能回 HTTP 状态码（200/401 皆算）即视为已就绪
    local code
    code=$(curl -s -o /dev/null -m 3 -w '%{http_code}' "http://127.0.0.1:$SERVER_PORT/" 2>/dev/null)
    [ -n "$code" ] && [ "$code" != "000" ]
}

stop_pid() {
    local pid="$1" i
    alive "$pid" || return 0
    [ "$pid" = "$$" ] && { log "拒绝停止自身进程"; return 1; }
    [ "$pid" = "$PPID" ] && { log "拒绝停止父进程"; return 1; }
    log "优雅停止 pid=[$pid] (kill -15)"
    kill -15 "$pid" 2>/dev/null
    for ((i = 0; i < STOP_TIMEOUT; i++)); do
        alive "$pid" || { log "pid=[$pid] 已退出"; return 0; }
        sleep 1
    done
    log "优雅停机超时，强制 kill -9 pid=[$pid]"
    kill -9 "$pid" 2>/dev/null
    sleep 1
    alive "$pid" && { log "pid=[$pid] 仍存活"; return 1; }
    return 0
}

start_jar() {
    local jar="$1" pid
    log "启动 [$jar]"
    # 9>&- 关闭交接锁的 fd，避免新 JVM 继承后一直占锁导致下次自更新被拒
    # cd 到部署根目录而非本次 release 目录：workspace-root 默认 ./workspaces 是相对 CWD 的，
    # 跟着 releases/{buildId} 走会让每次自更新都指向一个空的新工作空间
    (cd "$DEPLOY_DIR" && exec nohup "$JAVA_BIN" $JVM_OPTS -jar "$jar" $APP_ARGS) \
        9>&- </dev/null >>"$APP_LOG" 2>&1 &
    pid=$!
    echo "$pid" >"$PID_FILE"
    log "新进程 pid=[$pid]，写入 $PID_FILE"
    STARTED_PID="$pid"
}

wait_healthy() {
    local pid="$1" i
    for ((i = 0; i < HEALTH_TIMEOUT; i++)); do
        if ! alive "$pid"; then
            log "进程 pid=[$pid] 已退出，启动失败"
            return 1
        fi
        if http_up; then
            log "健康探测通过：pid=[$pid] 端口 [$SERVER_PORT] 已响应（等待 ${i}s）"
            return 0
        fi
        sleep 1
    done
    log "健康探测超时（${HEALTH_TIMEOUT}s）"
    return 1
}

write_status() {
    printf '%s|%s|%s|%s\n' "$1" "$2" "${3:-}" "$(date '+%Y-%m-%d %H:%M:%S')" >"$STATUS_FILE"
}

rollback() {
    log "!!!! 新版本启动失败，开始回滚 !!!!"
    alive "${STARTED_PID:-}" && stop_pid "$STARTED_PID"
    if [ -z "$OLD_JAR" ] || [ ! -f "$OLD_JAR" ]; then
        log "[FATAL] 无可回滚的旧版本产物（OLD_JAR=[$OLD_JAR]），服务当前处于停止状态，需要人工介入"
        write_status "FAILED_NO_ROLLBACK" "$BUILD_ID" ""
        exit 1
    fi
    start_jar "$OLD_JAR"
    if wait_healthy "$STARTED_PID"; then
        [ -n "$OLD_BUILD" ] && echo "$OLD_BUILD" >"$BUILD_FILE"
        log "回滚成功：已恢复 [$OLD_JAR] build=[$OLD_BUILD] pid=[$STARTED_PID]"
        write_status "ROLLED_BACK" "$OLD_BUILD" "$STARTED_PID"
        exit 1
    fi
    log "[FATAL] 回滚也失败，服务不可用，需要人工介入。日志：$APP_LOG"
    write_status "FAILED_ROLLBACK" "$OLD_BUILD" "$STARTED_PID"
    exit 1
}

# ---------- 3. 交接 ----------
log "等待 ${HANDOVER_DELAY}s，让触发本次自更新的 HTTP 响应先返回"
sleep "$HANDOVER_DELAY"

if [ -n "$OLD_PID" ]; then
    stop_pid "$OLD_PID" || log "旧进程未能完全停止，继续尝试启动新版本（端口可能仍被占用）"
fi

STARTED_PID=""
start_jar "$JAR_PATH"
if wait_healthy "$STARTED_PID"; then
    echo "$BUILD_ID" >"$BUILD_FILE"
    log "自更新成功：build=[$BUILD_ID] pid=[$STARTED_PID]"
    write_status "OK" "$BUILD_ID" "$STARTED_PID"
    log "==================== HANDOVER DONE ===================="
    exit 0
fi

log "新版本启动失败，app.log 末尾："
tail -n 30 "$APP_LOG" 2>/dev/null
rollback