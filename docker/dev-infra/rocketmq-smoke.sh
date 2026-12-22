#!/usr/bin/env bash
# 从仓库根目录运行。仅发送/拉取固定测试消息，不建卷、不重启、不修改系统 hosts。
set -euo pipefail
mode=${1:-container}
case "$mode" in container|host) ;; *) printf 'Usage: bash docker/dev-infra/rocketmq-smoke.sh [container|host]\n' >&2; exit 2 ;; esac
src=docker/dev-infra/rocketmq-smoke.java
test -f "$src"
dc=(docker compose --project-directory . --env-file .env -p bk-rag-dev-r01 -f docker-compose.r01.yml)
# 避免将烟测消息发到接错数据卷的 Broker。
broker=$("${dc[@]}" ps -q rocketmq-broker)
[[ $(docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}}:{{index .Config.Labels "com.docker.compose.service"}}:{{range .Mounts}}{{if eq .Destination "/home/rocketmq/store"}}{{.Name}}{{end}}{{end}}' "$broker") == bk-rag-dev-r01:rocketmq-broker:bk-rag-infra-r01_rocketmq-broker-data ]]
if [[ $mode == container ]]; then
  "${dc[@]}" exec -T rocketmq-namesrv sh -ec '
    d=$(mktemp -d /tmp/r01-rocketmq.XXXXXX); trap '\''rm -r "$d"'\'' EXIT
    cp /dev/stdin "$d/rocketmq-smoke.java"
    javac -J-Xmx64m -J-XX:ActiveProcessorCount=1 -encoding UTF-8 -cp "$ROCKETMQ_HOME/lib/*" -d "$d" "$d/rocketmq-smoke.java"
    timeout 55 java -Xms16m -Xmx64m -XX:MaxDirectMemorySize=32m -XX:ActiveProcessorCount=1 -cp "$d:$ROCKETMQ_HOME/lib/*" RocketMqR01Smoke rocketmq-namesrv:9876
  ' < "$src"
else
  # 仅验证宿主 JDK 17 客户端；此名称映射对其他进程无效。
  java=${JAVA_HOME:+$JAVA_HOME/bin/}java
  javac=${JAVA_HOME:+$JAVA_HOME/bin/}javac
  command -v "$java" >/dev/null && command -v "$javac" >/dev/null || { printf 'Set JAVA_HOME to a JDK 17 installation\n' >&2; exit 2; }
  day=.work/$(date +%F); mkdir -p "$day"
  d=$(mktemp -d "$day/r01-rocketmq.XXXXXX"); trap 'rm -r "$d"' EXIT
  mkdir "$d/rocketmq-sdk" "$d/rocketmq-classes"
  MSYS_NO_PATHCONV=1 "${dc[@]}" cp rocketmq-broker:/home/rocketmq/rocketmq-5.3.1/lib/. "$d/rocketmq-sdk/"
  sep=:; root=$PWD
  if [[ ${OS:-} == Windows_NT ]]; then sep=';'; root=$(cygpath -am "$PWD"); fi
  sdk="$root/$d/rocketmq-sdk/*"; classes="$root/$d/rocketmq-classes"
  "$javac" --release 8 -encoding UTF-8 -cp "$sdk" -d "$classes" "$src"
  MSYS2_ARG_CONV_EXCL='*' timeout 65 "$java" -Xms16m -Xmx96m -XX:ActiveProcessorCount=2 "-Duser.home=$root/$d" \
    "-Djdk.net.hosts.file=$root/docker/dev-infra/rocketmq-hosts" -cp "$classes$sep$sdk" RocketMqR01Smoke 127.0.0.1:9876
fi
