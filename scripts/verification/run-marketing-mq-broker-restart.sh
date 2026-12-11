#!/usr/bin/env bash
# 只启动本次隔离 RocketMQ 5.3.1；两条链各一条后停写，同一存储冷重启并只读核对。
set -euo pipefail
cd "$(dirname "$0")/../.."
# 单机 Broker 还会创建 HA 监听；只允许当前网络空间不存在非回环网卡。
if [[ ! -r /proc/net/dev ]] || ! awk 'NR>2 {split($1,a,":"); if (a[1]=="lo") seen=1; else other=1} END {exit !(seen && !other)}' /proc/net/dev; then
    echo '请在只有回环网卡的隔离 Linux 环境运行，并预热 Maven 依赖。' >&2
    exit 64
fi
r="$(cd "${ROCKETMQ_HOME:?请设置本机 RocketMQ 5.3.1 解包目录}" && pwd)"
for component in namesrv broker client; do
    [[ -f "$r/lib/rocketmq-$component-5.3.1.jar" ]] || exit 64
done
probe="$PWD/scripts/verification/MarketingMqRecoveryProbe.java"
mvn="${MAVEN_BIN:-mvn}"
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-mq-cold.XXXXXXXX")"
ns= broker=
namesrv=127.0.0.1:56876
broker_addr=127.0.0.1:56911
token="$(basename "$work" | cut -d. -f2)"
topics=("bk-marketing-publication-it-$token-ok" "bk-marketing-publication-it-$token-lost")
classpath="$r/conf:$r/lib/*"
# 端口被占用即失败，不改它的设置也不尝试关闭其他进程。
on_exit() {
    local status=$?
    trap - EXIT
    for pid in "$broker" "$ns"; do
        if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then kill -TERM "$pid" 2>/dev/null || true; fi
    done
    for pid in "$broker" "$ns"; do
        if [[ -n "$pid" ]]; then wait "$pid" 2>/dev/null || true; fi
    done
    if [[ "$status" -ne 0 ]]; then
        tail -n 24 "$work"/{namesrv,broker-1,broker-2,topic,probe}.log 2>/dev/null || true
        tail -n 30 "$work/home/logs/rocketmqlogs/broker.log" 2>/dev/null || true
    fi
    rm -rf -- "$work"
    exit "$status"
}
trap on_exit EXIT
mkdir -p "$work/home"
cat >"$work/namesrv.conf" <<CONFIG
listenPort=56876
bindAddress=127.0.0.1
kvConfigPath=$work/namesrv-kv.json
CONFIG
cat >"$work/broker.conf" <<CONFIG
brokerClusterName=LocalMarketingColdRestart
brokerName=local-marketing-cold
brokerId=0
listenPort=56911
bindAddress=127.0.0.1
brokerIP1=127.0.0.1
brokerIP2=127.0.0.1
haListenPort=56912
namesrvAddr=$namesrv
storePathRootDir=$work/store
storePathCommitLog=$work/store/commitlog
mapedFileSizeCommitLog=16777216
mapedFileSizeConsumeQueue=600000
flushDiskType=SYNC_FLUSH
autoCreateTopicEnable=false
enableControllerMode=false
CONFIG
wait_started() {
    local pid="$1" file="$2" pattern="$3" i
    for ((i=0; i<35; i++)); do
        kill -0 "$pid" 2>/dev/null || return 1
        grep -Fq "$pattern" "$file" && return 0
        sleep 1
    done
    return 1
}
start_broker() {
    local phase="$1"
    java -Xms192m -Xmx768m --add-opens=java.base/java.nio=ALL-UNNAMED \
        --add-exports=java.base/sun.nio.ch=ALL-UNNAMED "-Duser.home=$work/home" -cp "$classpath" \
        org.apache.rocketmq.broker.BrokerStartup -c "$work/broker.conf" >"$work/broker-$phase.log" 2>&1 &
    broker=$!
    wait_started "$broker" "$work/broker-$phase.log" 'The broker[local-marketing-cold, 127.0.0.1:56911] boot success.'
}
stop_broker() {
    local old="$broker" i
    kill -TERM "$old"
    for ((i=0; i<45; i++)); do
        if ! kill -0 "$old" 2>/dev/null; then
            wait "$old" 2>/dev/null || true
            broker=
            return 0
        fi
        sleep 1
    done
    echo '本次 Broker 未在期限内退出，不继续启动探针。' >&2
    return 1
}
snapshot() {
    local topic="$1" output="$2"
    java "-Duser.home=$work/home" -cp "$classpath" "$probe" "$namesrv" "$topic" >"$work/probe.log" 2>&1
    grep '^MQ_COLD_SNAPSHOT ' "$work/probe.log" >"$output"
    [[ "$(wc -l <"$output")" -eq 1 ]]
}
java -Xms96m -Xmx256m "-Duser.home=$work/home" -cp "$classpath" \
    org.apache.rocketmq.namesrv.NamesrvStartup -c "$work/namesrv.conf" >"$work/namesrv.log" 2>&1 &
ns=$!
wait_started "$ns" "$work/namesrv.log" "Name Server boot success. serializeType=JSON, address $namesrv"
start_broker 1
for i in 0 1; do
    topic="${topics[$i]}"
    java "-Duser.home=$work/home" -cp "$classpath" org.apache.rocketmq.tools.command.MQAdminStartup \
        updateTopic -n "$namesrv" -b "$broker_addr" -t "$topic" -r 1 -w 1 >"$work/topic.log" 2>&1
    grep -Fq "create topic to $broker_addr success" "$work/topic.log"
    fixture="mq-cold-$token-$i"
    loss=false
    [[ "$i" -eq 0 ]] || loss=true
    "$mvn" -o -B -ntp "$@" -pl listing-master-service,marketing-content-service -am test \
        -Dtest=LocalDraftProviderClasspathTest -Dsurefire.failIfNoSpecifiedTests=false "-DlocalDraftRehearsalId=$fixture"
    "$mvn" -o -B -ntp "$@" -pl agent-service -am test \
        -Dtest=SupervisedDraftLocalRehearsalTest -Dsurefire.failIfNoSpecifiedTests=false \
        "-DlocalDraftRehearsalId=$fixture" -DlocalListingJourney=true -DlocalListingJourneyMq=true \
        "-DlocalListingJourneyMqLostAck=$loss" "-DlocalPublicationMqTestTopic=$topic" "-DpublicationMqTestNamesrv=$namesrv"
    snapshot "$topic" "$work/before-$i"
done
# 发布链的测试进程已全部退出；恢复期间不创建主题、不启动生产者或执行业务。
stop_broker
start_broker 2
for i in 0 1; do
    snapshot "${topics[$i]}" "$work/after-$i"
    diff -u "$work/before-$i" "$work/after-$i"
    cat "$work/after-$i"
done
echo 'MARKETING_MQ_BROKER_COLD_RESTART_OK'
