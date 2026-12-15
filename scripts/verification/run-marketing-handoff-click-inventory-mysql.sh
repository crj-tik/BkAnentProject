#!/usr/bin/env bash
# 仅用合成原审批稿及受管 MySQL 检查双服务签名原生账；不启动 Broker 或外部渠道。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
umask 077
[[ "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
w="$(mktemp -d /tmp/bk-prepare-dual.XXXXXXXX)"
logs="${BK_PREPARE_DUAL_LOG_DIR:-$(mktemp -d /tmp/bk-prepare-dual-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup() {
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
GRANT SELECT,INSERT ON bk_agent.agent_supervised_publication_login_origin TO 'bk_publication_agent_probe'@'127.0.0.1';
GRANT SELECT,INSERT,UPDATE ON bk_marketing.* TO 'bk_publication_marketing_probe'@'127.0.0.1';
GRANT DELETE ON bk_marketing.a2a_request_nonce TO 'bk_publication_marketing_probe'@'127.0.0.1';
GRANT DELETE ON bk_marketing.a2a_task_execution_reservation TO 'bk_publication_marketing_probe'@'127.0.0.1';
CREATE TABLE bk_agent.bk_publication_prepare_fixture(nonce CHAR(64) PRIMARY KEY);
CREATE TABLE bk_marketing.bk_publication_prepare_fixture(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_agent.bk_publication_prepare_fixture VALUES ('$marker');
INSERT INTO bk_marketing.bk_publication_prepare_fixture VALUES ('$marker');
GRANT SELECT ON bk_agent.bk_publication_prepare_fixture TO 'bk_publication_agent_probe'@'127.0.0.1';
SQL
id="nativeprep-$$"
mvn="${MAVEN_BIN:-mvn}"
"$mvn" -B -ntp "$@" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=LocalDraftProviderClasspathTest "-DlocalDraftRehearsalId=$id" test >"$logs/marketing-compile.log" 2>&1
BK_PREPARE_ORIGIN_MYSQL_PORT="$mysql_port" BK_PREPARE_ORIGIN_MYSQL_SECRET="$password" BK_PREPARE_ORIGIN_FIXTURE="$marker" \
    BK_TEST_MANUAL_PUBLISH_ORIGIN=1 BK_TEST_MARKETING_PUBLISH_UNKNOWN=1 BK_EXTERNAL_LIVE_RECEIPT=1 BK_CLICK_ENUM_PROOF_FILE="$w/click-proof.json" "$mvn" -B -ntp "$@" -pl agent-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=SupervisedPublicationLocalRehearsalTest#signedNativePrepareMatchesAgentAndMarketingReceipts \
    "-DlocalPublicationRehearsalId=$id" -DlocalNativePrepareOrigin=true test >"$logs/dual-test.log" 2>&1
check_sql="SELECT o.company_id,o.department_id,o.actor_user_id,o.command_hash,o.content_revision,o.content_hash,
                o.plan_id,o.plan_version,o.snapshot_hash,o.result_message_id
 FROM bk_agent.agent_supervised_publication_command a
 JOIN bk_marketing.marketing_publication_prepare_origin o ON BINARY o.message_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(a.outbound_json,'$.messageId'))
     AND o.company_id=a.prepare_company_id AND o.department_id=a.prepare_department_id
     AND BINARY CAST(o.actor_user_id AS CHAR)=BINARY a.prepare_actor_id AND BINARY o.command_hash=BINARY a.prepare_outbound_hash
 JOIN bk_marketing.marketing_publication_workflow_receipt r ON r.task_id=o.task_id AND r.message_id=o.message_id
     AND r.command_hash=o.command_hash
 JOIN bk_marketing.marketing_publication_workflow w ON w.task_id=o.task_id AND w.stage='DONE'
 WHERE a.request_id='native-exact-prepare' AND o.company_id=11 AND o.department_id=17 AND o.actor_user_id=42
     AND BINARY o.content_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(a.outbound_json,'$.payload.approvedDraft.contentId'))
     AND o.content_revision=JSON_EXTRACT(a.outbound_json,'$.payload.approvedDraft.revision')
     AND BINARY o.content_hash=BINARY JSON_UNQUOTE(JSON_EXTRACT(a.outbound_json,'$.payload.approvedDraft.contentHash'))
     AND BINARY o.plan_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(a.response_json,'$.payload.view.ref.planId'))
     AND o.plan_version=JSON_EXTRACT(a.response_json,'$.payload.view.ref.planVersion')
     AND BINARY o.snapshot_hash=BINARY JSON_UNQUOTE(JSON_EXTRACT(a.response_json,'$.payload.view.ref.snapshotHash'))
     AND BINARY o.result_message_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(a.response_json,'$.messageId'))
     AND BINARY o.result_message_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))
     AND JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.status'))='WAITING_HUMAN'"
before="$(sale_mysql_root -e "$check_sql")"
[[ -n "$before" && "$(printf '%s\n' "$before" | wc -l)" == 1 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_prepare_origin')" == 2 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 1 ]]
click_sql="SELECT o.company_id,o.department_id,o.actor_id,o.operation,o.outbound_hash,o.wait_message_id,
    o.content_revision,o.content_hash,o.plan_id,o.plan_version,o.snapshot_hash,JSON_UNQUOTE(JSON_EXTRACT(c.response_json,'$.messageId'))
 FROM bk_agent.agent_supervised_publication_click_origin o
 JOIN bk_agent.agent_supervised_publication_command c ON c.run_id=o.run_id AND c.request_id=o.request_id
 JOIN bk_marketing.marketing_publication_prepare_origin p ON BINARY p.task_id=BINARY o.task_id
    AND BINARY p.plan_id=BINARY o.plan_id AND p.plan_version=o.plan_version
    AND BINARY p.snapshot_hash=BINARY o.snapshot_hash AND BINARY p.content_hash=BINARY o.content_hash
    AND p.content_revision=o.content_revision AND BINARY p.result_message_id=BINARY o.wait_message_id
 JOIN bk_marketing.marketing_publication_workflow_receipt r ON BINARY r.task_id=BINARY o.task_id
    AND BINARY r.message_id=BINARY o.message_id AND BINARY r.command_hash=BINARY o.outbound_hash
 WHERE o.company_id=11 AND o.department_id=17 AND o.operation='marketing.campaign.publish'
   AND JSON_UNQUOTE(JSON_EXTRACT(c.outbound_json,'$.payload.decision'))='PUBLISH'
   AND JSON_UNQUOTE(JSON_EXTRACT(c.response_json,'$.payload.humanAction'))='marketing.restore-channel-login'
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))=BINARY JSON_UNQUOTE(JSON_EXTRACT(c.response_json,'$.messageId')) ORDER BY o.message_id"
click="$(sale_mysql_root -e "$click_sql")"
[[ -n "$click" && "$(printf '%s\n' "$click" | wc -l)" == 2 ]]
[[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_supervised_publication_click_origin')" == 3 ]]
waiting="$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_publication_click_origin WHERE admission_kind='WAIT_LOGIN' AND attempt_id IS NULL AND attempt_receipt_id IS NULL")"
[[ "$waiting" == 2 ]]
unknown_sql="SELECT m.command_hash,m.plan_id,m.snapshot_hash,m.attempt_id,m.attempt_receipt_id,
                d.attempt_version,JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))
 FROM bk_marketing.marketing_publication_click_origin m
 JOIN bk_agent.agent_supervised_publication_click_origin a ON BINARY a.task_id=BINARY m.task_id
    AND BINARY a.message_id=BINARY m.message_id AND a.company_id=m.company_id AND a.department_id=m.department_id
    AND BINARY a.actor_id=BINARY CAST(m.actor_user_id AS CHAR) AND BINARY a.outbound_hash=BINARY m.command_hash
    AND BINARY a.wait_message_id=BINARY m.wait_message_id AND BINARY a.plan_id=BINARY m.plan_id
    AND a.plan_version=m.plan_version AND BINARY a.snapshot_hash=BINARY m.snapshot_hash
    AND BINARY a.content_id=BINARY m.content_id AND a.content_revision=m.content_revision AND BINARY a.content_hash=BINARY m.content_hash
 JOIN bk_agent.agent_supervised_publication_command c ON c.run_id=a.run_id AND c.request_id=a.request_id
 JOIN bk_marketing.marketing_publication_delivery_attempt d ON BINARY d.task_id=BINARY m.task_id
    AND BINARY d.message_id=BINARY m.message_id AND d.attempt_id=m.attempt_id AND d.receipt_id=m.attempt_receipt_id
 JOIN bk_marketing.marketing_publication_workflow_receipt r ON r.task_id=m.task_id AND r.message_id=m.message_id
    AND BINARY r.command_hash=BINARY m.command_hash
 WHERE a.request_id='native-click-unknown' AND m.admission_kind='ATTEMPT_CLAIM'
   AND d.status='OUTCOME_UNKNOWN' AND d.external_id IS NULL AND d.attempt_version=3
   AND JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.payload.status'))='OUTCOME_UNKNOWN'
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.payload.receiptId'))=BINARY d.receipt_id
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))=BINARY JSON_UNQUOTE(JSON_EXTRACT(c.response_json,'$.messageId'))"
unknown="$(sale_mysql_root -e "$unknown_sql")"
[[ -n "$unknown" && "$(printf '%s\n' "$unknown" | wc -l)" == 1 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_click_origin')" == 3 ]]
restart_sale_mysql
[[ "$(sale_mysql_root -e "$unknown_sql")" == "$unknown" ]]
[[ "$(sale_mysql_root -e "$click_sql")" == "$click" ]]
[[ "$(sale_mysql_root -e "$check_sql")" == "$before" ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 1 ]]
BK_PREPARE_ORIGIN_MYSQL_PORT="$mysql_port" BK_PREPARE_ORIGIN_MYSQL_SECRET="$password" BK_PREPARE_ORIGIN_FIXTURE="$marker" \
    BK_CLICK_ENUM_PROOF_FILE="$w/click-proof.json" "$mvn" -B -ntp "$@" -pl marketing-content-service -am \
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest=MarketingClickInventoryNativeTest test >"$logs/cold-click-enum.log" 2>&1
grep -Fx HANDOFF_EXTERNAL_UNKNOWN_REAL_ONE_ORIGINAL_ACK_COLD_OK "$logs/cold-click-enum.log"
echo HANDOFF_PUBLISH_CLICK_ANONYMOUS_TWO_CLASSES_COLD_OK

