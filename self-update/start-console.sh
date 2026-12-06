#!/usr/bin/env bash
# Bootstrap the console host behind a target-node daemon that owns the existing entry port.
set -euo pipefail
CONSOLE_SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
CONSOLE_DEPLOY_DIR="$(cd -- "$CONSOLE_SCRIPT_DIR/.." && pwd)"
CONSOLE_CONFIG="${1:?Usage: bash self-update/start-console.sh /absolute/project.json /absolute/quick-deploy-console.jar [--quick-deploy.remote-plugin-home=PATH]}"
CONSOLE_JAR="${2:?Provide the initial console JAR path}"
shift 2
[ -f "$CONSOLE_CONFIG" ] || { echo "Missing project config: $CONSOLE_CONFIG" >&2; exit 1; }
[ -f "$CONSOLE_JAR" ] || { echo "Missing console JAR: $CONSOLE_JAR" >&2; exit 1; }
CONSOLE_JAVA="${JAVA_BIN:-java}"
CONSOLE_PLUGIN_SOURCE="$CONSOLE_DEPLOY_DIR/plugins/quick-deploy-remote-plugin.jar"
[ -f "$CONSOLE_PLUGIN_SOURCE" ] || { echo 'Missing plugins/quick-deploy-remote-plugin.jar; extract the complete distribution.' >&2; exit 1; }

normalize_plugin_home() {
    local raw="$1"
    while [ "$raw" != "/" ] && [[ "$raw" == */ ]]; do
        raw="${raw%/}"
    done
    printf '%s' "$raw"
}

CONSOLE_CLI_PLUGIN_HOME=""
while [ $# -gt 0 ]; do
    case "$1" in
        --quick-deploy.remote-plugin-home=*)
            CONSOLE_CLI_PLUGIN_HOME="${1#--quick-deploy.remote-plugin-home=}"
            shift
            ;;
        --quick-deploy.remote-plugin-home)
            [ $# -ge 2 ] || { echo "Missing value for $1" >&2; exit 1; }
            CONSOLE_CLI_PLUGIN_HOME="$2"
            shift 2
            ;;
        *)
            echo "Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

CONSOLE_ENV_PLUGIN_HOME="${CONSOLE_CLI_PLUGIN_HOME:-${QUICK_DEPLOY_PLUGIN_HOME:-}}"
if [ -n "$CONSOLE_ENV_PLUGIN_HOME" ]; then
    CONSOLE_ENV_PLUGIN_HOME="$(normalize_plugin_home "$CONSOLE_ENV_PLUGIN_HOME")"
fi

if ! CONSOLE_CONFIG_PLUGIN_HOME="$("$CONSOLE_JAVA" -jar "$CONSOLE_PLUGIN_SOURCE" resolve-plugin-home --request "$CONSOLE_CONFIG")"; then
    echo "Failed to resolve --quick-deploy.remote-plugin-home from $CONSOLE_CONFIG: $CONSOLE_CONFIG_PLUGIN_HOME" >&2
    exit 1
fi

if [ -n "$CONSOLE_ENV_PLUGIN_HOME" ] && [ -n "$CONSOLE_CONFIG_PLUGIN_HOME" ] && [ "$CONSOLE_ENV_PLUGIN_HOME" != "$CONSOLE_CONFIG_PLUGIN_HOME" ]; then
    echo "Plugin home mismatch: env/CLI ($CONSOLE_ENV_PLUGIN_HOME) vs config appArgs ($CONSOLE_CONFIG_PLUGIN_HOME)" >&2
    exit 1
fi

CONSOLE_PLUGIN_HOME="${CONSOLE_ENV_PLUGIN_HOME:-${CONSOLE_CONFIG_PLUGIN_HOME:-$HOME/.quick-deploy/remote-plugin}}"
CONSOLE_PLUGIN_HOME="$(normalize_plugin_home "$CONSOLE_PLUGIN_HOME")"
[[ "$CONSOLE_PLUGIN_HOME" == /* ]] || { echo "Plugin home must be an absolute path: $CONSOLE_PLUGIN_HOME" >&2; exit 1; }
echo "Using plugin home: $CONSOLE_PLUGIN_HOME"

umask 077
mkdir -p "$CONSOLE_PLUGIN_HOME"
chmod 700 "$CONSOLE_PLUGIN_HOME"
CONSOLE_PING="$(mktemp "$CONSOLE_PLUGIN_HOME/ping-XXXXXX.json")"
trap 'rm -f "$CONSOLE_PING"' EXIT
printf '%s' '{"action":"ping"}' > "$CONSOLE_PING"
CONSOLE_PLUGIN_JAR=""
if [ -f "$CONSOLE_PLUGIN_HOME/current.jar.path" ]; then
    CONSOLE_PLUGIN_JAR="$(cat "$CONSOLE_PLUGIN_HOME/current.jar.path")"
    [[ "$CONSOLE_PLUGIN_JAR" == "$CONSOLE_PLUGIN_HOME"/plugin-*.jar && -f "$CONSOLE_PLUGIN_JAR" ]] || {
        echo 'Cannot find the installed target-node daemon JAR. Check current.jar.path.' >&2; exit 1;
    }
fi
if "$CONSOLE_JAVA" -jar "$CONSOLE_PLUGIN_SOURCE" ctl --home "$CONSOLE_PLUGIN_HOME" --request "$CONSOLE_PING" >/dev/null 2>&1; then
    [ -n "$CONSOLE_PLUGIN_JAR" ] || { echo 'Running daemon has no current.jar.path.' >&2; exit 1; }
else
    if [ -z "$CONSOLE_PLUGIN_JAR" ]; then
        CONSOLE_HASH="$(sha256sum "$CONSOLE_PLUGIN_SOURCE" | cut -d ' ' -f 1)"
        CONSOLE_PLUGIN_JAR="$CONSOLE_PLUGIN_HOME/plugin-$CONSOLE_HASH.jar"
        [ -f "$CONSOLE_PLUGIN_JAR" ] || cp "$CONSOLE_PLUGIN_SOURCE" "$CONSOLE_PLUGIN_JAR"
    fi
    if command -v setsid >/dev/null 2>&1; then
        ( cd "$CONSOLE_DEPLOY_DIR" && exec setsid "$CONSOLE_JAVA" -jar "$CONSOLE_PLUGIN_JAR" daemon --home "$CONSOLE_PLUGIN_HOME" ) </dev/null >>"$CONSOLE_PLUGIN_HOME/daemon.log" 2>&1 &
    else
        ( cd "$CONSOLE_DEPLOY_DIR" && exec nohup "$CONSOLE_JAVA" -jar "$CONSOLE_PLUGIN_JAR" daemon --home "$CONSOLE_PLUGIN_HOME" ) </dev/null >>"$CONSOLE_PLUGIN_HOME/daemon.log" 2>&1 &
    fi
    CONSOLE_READY=false
    for ((CONSOLE_ATTEMPT=0; CONSOLE_ATTEMPT<30; CONSOLE_ATTEMPT++)); do
        if "$CONSOLE_JAVA" -jar "$CONSOLE_PLUGIN_JAR" ctl --home "$CONSOLE_PLUGIN_HOME" --request "$CONSOLE_PING" >/dev/null 2>&1; then CONSOLE_READY=true; break; fi
        sleep 0.3
    done
    "$CONSOLE_READY" || { echo "Plugin failed to start; inspect $CONSOLE_PLUGIN_HOME/daemon.log" >&2; exit 1; }
    printf '%s' "$CONSOLE_PLUGIN_JAR" > "$CONSOLE_PLUGIN_HOME/current.jar.path.tmp"
    mv "$CONSOLE_PLUGIN_HOME/current.jar.path.tmp" "$CONSOLE_PLUGIN_HOME/current.jar.path"
fi
"$CONSOLE_JAVA" -jar "$CONSOLE_PLUGIN_JAR" bootstrap-console --home "$CONSOLE_PLUGIN_HOME" --request "$CONSOLE_CONFIG" --jar "$CONSOLE_JAR"
echo 'Console host is ready behind its configured entryPort. Open plugins.html to manage console plugin versions.'
