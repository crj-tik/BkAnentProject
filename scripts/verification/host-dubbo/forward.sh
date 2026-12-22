#!/bin/sh
set -eu
if [ "${1:-}" = listen ]; then
    test -n "$TARGET_ID" || { echo 'Run bridge.py up first' >&2; exit 1; }
    exec nc -lk -p "$RPC_PORT" -e /bin/sh /forward.sh
fi
if [ "${1:-}" = check ]; then
    # 服务名必须唯一指向已核实的实例。旧实例退网后不得自动跟随新提供者。
    resolve() { nslookup "$1" | awk '/^Name:/{answer=1} answer && /^Address:/{print $2}'; }
    target=$(resolve "$TARGET_ID")
    test -n "$target" && test "$target" = "$(resolve "$TARGET_SERVICE")" || exit 1
    netstat -lnt | grep -q ":$RPC_PORT .*LISTEN"
    exec nc -zw2 "$TARGET_SERVICE" "$RPC_PORT"
fi
# 固定到容器 ID 的 Docker DNS；旧实例删除后不可转向恰好复用其 IP 的进程。
exec nc "$TARGET_ID" "$RPC_PORT"
