#!/bin/sh
# 在 r01 工作台内重跑：docker exec bk-rag-workbench-r01-rag-workbench-1 sh /workspace/scripts/verification/rag-workbench-es.sh
set -eu
fail() { printf '%s\n' "$1" >&2; exit 1; }
[ "$#" -eq 0 ] || fail 'No target, query or other arguments are accepted.'
[ -f /.dockerenv ] || fail 'Run inside the r01 Docker workbench.'
root=/workspace
src=$root/scripts/verification/host-es/HostEsProbe.java
package=$root/rag-service/target/rag-service-1.0.0-SNAPSHOT.jar
origin=workspace-target
if [ ! -f "$package" ]; then
    package=/opt/rag-artifacts/rag-service.jar
    origin=mounted-existing-jar
fi
[ -r "$src" ] && [ -r "$root/nacos/rag-service.yaml" ] || fail 'Missing probe or managed template.'
[ -f "$package" ] && [ -r "$package" ] || fail 'Missing packaged RAG JAR in target or read-only artifact mount.'
if [ "$origin" = mounted-existing-jar ]; then
    # 回退制品只接受约定位置的单文件只读挂载，不接受可写共享目录。
    grep -Eq '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ /opt/rag-artifacts/rag-service\.jar ro(,| )' /proc/self/mountinfo \
        || fail 'Fallback JAR must be a read-only file mount.'
fi

# JDK 不继承代理、凭据、JVM 选项或任何 RAG 配置；不启动 Spring 容器。
umask 077
work=$(mktemp -d /tmp/rag-workbench-es.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
trap 'exit 1' HUP INT TERM
cd "$work"
clean() { env -i PATH="$PATH" HOME="$work" LANG=C.UTF-8 "$@"; }
clean jar xf "$package" BOOT-INF/classes BOOT-INF/lib
mkdir probe
cp=BOOT-INF/classes:BOOT-INF/lib/'*'
clean javac -proc:none --release 17 -encoding UTF-8 -cp "$cp" -d probe "$src"
# HC4 wire/trace 与第三方告警不允许把头、请求或响应体带出工作台。
printf '%s\n' '<configuration><root level="OFF"/></configuration>' > quiet.xml
digest=$(sha256sum "$package")
printf 'scope=WorkbenchDev artifact=%s sha256=%s production=packaged probe=compiled-here endpoint=http://elasticsearch:9200 policy=managed-template\n' "$origin" "${digest%% *}"
clean java -Xmx192m -XX:ActiveProcessorCount=2 -Dlogback.configurationFile="$work/quiet.xml" \
    -cp "probe:$cp" verification.hostes.HostEsProbe WorkbenchDev
