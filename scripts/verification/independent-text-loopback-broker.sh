# 独立原文专用合成 Broker；默认不加载、不接触旧主题，不注册消费者。
start_independent_text_test_broker() {
    local rocket component port nsport bkport haport
    # Broker 存在额外的 HA 监听；有任何非回环网卡就拒绝启动。
    if [[ ! -r /proc/net/dev ]] || ! awk 'NR>2 {split($1,a,":"); if(a[1]=="lo") seen=1; else other=1} END {exit !(seen && !other)}' /proc/net/dev; then
        echo 'MQ 用权验收要求仅有回环网卡的 Linux 环境。' >&2
        return 64
    fi
    rocket="$(cd "${ROCKETMQ_HOME:?请指定已解包的本机 RocketMQ 5.3.1}" && pwd)"
    for component in namesrv broker client; do
        [[ -f "$rocket/lib/rocketmq-$component-5.3.1.jar" ]] || return 64
    done
    read -r nsport bkport haport < <(python3 - <<'PY'
import random
import socket
for _ in range(120):
    base = random.SystemRandom().randrange(30000, 55000, 5)
    held = []
    try:
        for port in range(base, base + 5):
            listener = socket.socket()
            held.append(listener)
            listener.bind(("127.0.0.1", port))
        print(base, base + 3, base + 4)
        break
    except OSError:
        continue
    finally:
        for listener in held:
            listener.close()
else:
    raise SystemExit("无法获取隔离任意端口")
PY
)
    for port in "$nsport" "$bkport" "$haport"; do [[ "$port" =~ ^[0-9]{5}$ ]] || return 64; done
    mkdir "$w/mq"
    department_namesrv="127.0.0.1:$nsport"
    department_broker_addr="127.0.0.1:$bkport"
    department_topic="bk-internal-text-$(basename "$w" | tr -cd 'A-Za-z0-9_-')"
    local mq_vm=(-XX:ActiveProcessorCount=3 -XX:+UseSerialGC)
    if [[ -n "${BK_ONSALE_FRONTEND_DIR:-}" ]]; then
        mq_vm=(-XX:ActiveProcessorCount=3 -XX:+UseSerialGC)
    fi
    department_mq_java=(env -i PATH="$PATH" HOME="$w/mq" ROCKETMQ_HOME="$rocket" LANG=C.UTF-8 "$java_bin" "${mq_vm[@]}" "-Duser.home=$w/mq" -cp "$rocket/conf:$rocket/lib/*")
    cat > "$w/mq/namesrv.conf" <<CONFIG
listenPort=$nsport
bindAddress=127.0.0.1
kvConfigPath=$w/mq/namesrv-kv.json
CONFIG
    cat > "$w/mq/broker.conf" <<CONFIG
brokerClusterName=LocalIndependentText
brokerName=isolated-text
brokerId=0
listenPort=$bkport
bindAddress=127.0.0.1
brokerIP1=127.0.0.1
brokerIP2=127.0.0.1
haListenPort=$haport
namesrvAddr=$department_namesrv
storePathRootDir=$w/mq/store
storePathCommitLog=$w/mq/store/commitlog
mapedFileSizeCommitLog=16777216
mapedFileSizeConsumeQueue=600000
flushDiskType=SYNC_FLUSH
autoCreateTopicEnable=false
enableControllerMode=false
CONFIG
    "${department_mq_java[@]}" -Xms96m -Xmx256m org.apache.rocketmq.namesrv.NamesrvStartup \
        -c "$w/mq/namesrv.conf" > "$logs/namesrv.log" 2>&1 & ns=$!
    wait_independent_text_broker "$ns" "$logs/namesrv.log" "Name Server boot success. serializeType=JSON, address $department_namesrv"
    "${department_mq_java[@]}" -Xms192m -Xmx512m --add-opens=java.base/java.nio=ALL-UNNAMED \
        --add-exports=java.base/sun.nio.ch=ALL-UNNAMED org.apache.rocketmq.broker.BrokerStartup \
        -c "$w/mq/broker.conf" > "$logs/broker.log" 2>&1 & broker=$!
    wait_independent_text_broker "$broker" "$logs/broker.log" "The broker[isolated-text, $department_broker_addr] boot success."
    "${department_mq_java[@]}" -Xms64m -Xmx256m org.apache.rocketmq.tools.command.MQAdminStartup \
        updateTopic -n "$department_namesrv" -b "$department_broker_addr" -t "$department_topic" -r 1 -w 1 > "$logs/topic.log" 2>&1
    grep -Fq "create topic to $department_broker_addr success" "$logs/topic.log"
    # 创建专用主题成功后还要检查它确实是空的，才允许营销进程启动生产者。
    "${department_mq_java[@]}" "$root/scripts/verification/DepartmentTextMqProbe.java" "$department_namesrv" "$department_topic" \
        > "$logs/mq-empty.log" 2>&1
    grep -Fx 'INTERNAL_TEXT_BROKER_EXCLUSIVE_EMPTY_OK' "$logs/mq-empty.log"
}

wait_independent_text_broker() {
    local pid="$1" file="$2" pattern="$3" i budget=95
    if [[ -n "${BK_ONSALE_FRONTEND_DIR:-}" ]]; then budget=120; fi
    for ((i=0; i<budget; i++)); do
        kill -0 "$pid" 2>/dev/null || return 1
        grep -Fq "$pattern" "$file" && return 0
        sleep 1
    done
    printf '隔离 MQ 冷启未就绪：%s\n' "${file##*/}" >&2
    return 1
}
