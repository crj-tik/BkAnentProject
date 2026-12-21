#!/bin/sh
set -eu
if [ "${1:-}" = listen ]; then
    exec nc -lk -p "$RPC_PORT" -e /bin/sh /forward.sh
fi
# 固定到容器 ID 的 Docker DNS；旧实例删除后不可转向恰好复用其 IP 的进程。
exec nc "$TARGET_ID" "$RPC_PORT"
