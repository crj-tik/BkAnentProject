#!/usr/bin/env bash
# 仅用合成原审批稿及受管 MySQL 检查双服务签名原生账；不启动 Broker 或外部渠道。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
umask 077
[[ "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
w="$(mktemp -d /tmp/bk-native-broker-click.XXXXXXXX)"
logs="${BK_NATIVE_BROKER_LOG_DIR:-$(mktemp -d /tmp/bk-native-broker-click-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid= ns= broker=
cleanup() {
    for child in "$broker" "$ns"; do
        if [[ -n "$child" ]]; then kill -TERM "$child" 2>/dev/null || true; wait "$child" 2>/dev/null || true; fi
    done
    if [[ -n "$sale_mysql_pid" ]]; then
        kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" 2>/dev/null || true
    fi
    rm -rf -- "$w"
}
trap cleanup EXIT
native_listing=false native_customer=false native_auth=false native_internal=false
source "$root/scripts/verification/packaged-sale-native-mysql.sh"
start_sale_mysql
password="$(openssl rand -hex 32)"
marker="$(openssl rand -hex 32)"
sale_mysql_root <<SQL
CREATE USER 'bk_publication_agent_probe'@'127.0.0.1' IDENTIFIED BY '$password';
CREATE USER 'bk_publication_marketing_probe'@'127.0.0.1' IDENTIFIED BY '$password';
GRANT SELECT,INSERT,UPDATE ON bk_agent.agent_supervised_publication_workflow TO 'bk_publication_agent_probe'@'127.0.0.1';
GRANT SELECT,INSERT,UPDATE ON bk_agent.agent_supervised_publication_command TO 'bk_publication_agent_probe'@'127.0.0.1';
GRANT SELECT,INSERT ON bk_agent.agent_supervised_publication_click_origin TO 'bk_publication_agent_probe'@'127.0.0.1';
GRANT SELECT,INSERT,UPDATE ON bk_marketing.* TO 'bk_publication_marketing_probe'@'127.0.0.1';
GRANT DELETE ON bk_marketing.a2a_request_nonce TO 'bk_publication_marketing_probe'@'127.0.0.1';
GRANT DELETE ON bk_marketing.a2a_task_execution_reservation TO 'bk_publication_marketing_probe'@'127.0.0.1';
CREATE TABLE bk_agent.bk_publication_prepare_fixture(nonce CHAR(64) PRIMARY KEY);
CREATE TABLE bk_marketing.bk_publication_prepare_fixture(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_agent.bk_publication_prepare_fixture VALUES ('$marker');
INSERT INTO bk_marketing.bk_publication_prepare_fixture VALUES ('$marker');
GRANT SELECT ON bk_agent.bk_publication_prepare_fixture TO 'bk_publication_agent_probe'@'127.0.0.1';
SQL
id="native-broker-$$"
mvn="${MAVEN_BIN:-mvn}"
"$mvn" -B -ntp "$@" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=LocalDraftProviderClasspathTest "-DlocalDraftRehearsalId=$id" test >"$logs/marketing-compile.log" 2>&1
java_bin="$(command -v java)"
source "$root/scripts/verification/marketing-case-loopback-broker.sh"
start_case_loopback_broker
# 冷探针只读，不确认消费，不启动原业务消费者；Agent 只准全新一条明确确认。
BK_PREPARE_ORIGIN_MYSQL_PORT="$mysql_port" BK_PREPARE_ORIGIN_MYSQL_SECRET="$password" BK_PREPARE_ORIGIN_FIXTURE="$marker" \
    BK_NATIVE_SINGLE_BROKER_NAMESRV="$namesrv" BK_NATIVE_SINGLE_BROKER_TOPIC="$topic" \
    BK_NATIVE_SINGLE_BROKER_OUTPUT="$w/signed-receipt.json" \
    "$mvn" -B -ntp "$@" -pl agent-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=SupervisedPublicationLocalRehearsalTest#signedNativePrepareMatchesAgentAndMarketingReceipts \
    "-DlocalPublicationRehearsalId=$id" -DlocalNativePrepareOrigin=true test >"$logs/dual-test.log" 2>&1
# 先验证同原键的实际消息，随后数据库和 Broker 原存储都冷启，不补投。
snapshot() {
    "${mq_java[@]}" "$root/scripts/verification/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --onsale "$w/signed-receipt.json" >"$1" 2>&1
    grep -Fx 'PACKAGED_ONSALE_MQ_ONLY_ONE_MATCHED_MESSAGE_OK' "$1"
    [[ "$(grep -c '^MQ_COLD_SNAPSHOT ' "$1")" == 1 ]]
}
snapshot "$logs/mq-warm.log"
read_sql="SELECT o.company_id,o.department_id,o.actor_user_id,o.command_hash,o.content_revision,o.content_hash,
    o.plan_version,o.snapshot_hash,d.attempt_id,d.receipt_id,d.attempt_version,JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))
 FROM bk_marketing.marketing_publication_click_origin o
 JOIN bk_agent.agent_supervised_publication_click_origin a ON BINARY a.message_id=BINARY o.message_id
    AND BINARY a.task_id=BINARY o.task_id AND a.company_id=o.company_id AND a.department_id=o.department_id
    AND BINARY a.outbound_hash=BINARY o.command_hash AND BINARY a.content_id=BINARY o.content_id
    AND a.content_revision=o.content_revision AND BINARY a.content_hash=BINARY o.content_hash
    AND BINARY a.plan_id=BINARY o.plan_id AND a.plan_version=o.plan_version AND BINARY a.snapshot_hash=BINARY o.snapshot_hash
    AND BINARY a.wait_message_id=BINARY o.wait_message_id AND BINARY a.actor_id=BINARY CAST(o.actor_user_id AS CHAR)
 JOIN bk_agent.agent_supervised_publication_command c ON c.run_id=a.run_id AND c.request_id=a.request_id
 JOIN bk_marketing.marketing_publication_delivery_attempt d ON d.attempt_id=o.attempt_id AND d.receipt_id=o.attempt_receipt_id
    AND BINARY d.task_id=BINARY o.task_id AND BINARY d.message_id=BINARY o.message_id
    AND BINARY d.plan_id=BINARY o.plan_id AND d.plan_version=o.plan_version AND BINARY d.snapshot_hash=BINARY o.snapshot_hash
 JOIN bk_marketing.marketing_publication_workflow_receipt r ON r.task_id=o.task_id AND r.message_id=o.message_id
    AND BINARY r.command_hash=BINARY o.command_hash
 WHERE a.request_id='native-broker-publish' AND o.admission_kind='ATTEMPT_CLAIM'
   AND d.status='ENQUEUED' AND d.platform='PUBLICATION_MQ' AND d.external_id IS NULL AND d.attempt_version=3
   AND JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.payload.status'))='ENQUEUED'
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.payload.queueMessageKey'))=BINARY d.attempt_id
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.payload.receiptId'))=BINARY d.receipt_id
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))=BINARY JSON_UNQUOTE(JSON_EXTRACT(c.response_json,'$.messageId'))"
before="$(sale_mysql_root -e "$read_sql")"
[[ -n "$before" && "$(printf '%s\n' "$before" | wc -l)" == 1 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 1 ]]
restart_sale_mysql
[[ "$(sale_mysql_root -e "$read_sql")" == "$before" ]]
kill -TERM "$broker"
wait "$broker" || true
broker=
"${mq_java[@]}" -Xms192m -Xmx512m --add-opens=java.base/java.nio=ALL-UNNAMED \
    --add-exports=java.base/sun.nio.ch=ALL-UNNAMED org.apache.rocketmq.broker.BrokerStartup \
    -c "$w/mq/broker.conf" >"$logs/broker-restarted.log" 2>&1 & broker=$!
broker_port="$(awk -F= '$1=="listenPort" {print $2}' "$w/mq/broker.conf")"
wait_case_broker "$broker" "$logs/broker-restarted.log" "The broker[packaged-case, 127.0.0.1:$broker_port] boot success."
snapshot "$logs/mq-cold.log"
diff -u <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-warm.log") <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-cold.log")
"${mq_java[@]}" "$root/scripts/verification/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" \
    --onsale-proof "$w/signed-receipt.json" "$w/broker-read.json" >"$logs/mq-proof.log" 2>&1
diff -u <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-cold.log") <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-proof.log")
BK_PREPARE_ORIGIN_MYSQL_PORT="$mysql_port" BK_PREPARE_ORIGIN_MYSQL_SECRET="$password" BK_PREPARE_ORIGIN_FIXTURE="$marker" \
    BK_NATIVE_BROKER_PHYSICAL_READ="$w/broker-read.json" "$mvn" -B -ntp "$@" -pl marketing-content-service -am \
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest=MarketingBrokerPublicationSourceNativeTest test >"$logs/broker-proof.log" 2>&1
echo HANDOFF_SIGNED_PHYSICAL_BROKER_PROOF_COLD_OK

