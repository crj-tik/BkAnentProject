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
    BK_TEST_MANUAL_PUBLISH_ORIGIN=1 BK_TEST_NATIVE_LOGIN_ORIGIN=1 "$mvn" -B -ntp "$@" -pl agent-service -am -Dsurefire.failIfNoSpecifiedTests=false \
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
 JOIN bk_marketing.marketing_publication_workflow w ON w.task_id=o.task_id AND w.stage='WAITING_CONFIRM'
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
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_prepare_origin')" == 1 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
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
   AND BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))=BINARY JSON_UNQUOTE(JSON_EXTRACT(c.response_json,'$.messageId'))"
click="$(sale_mysql_root -e "$click_sql")"
[[ -n "$click" && "$(printf '%s\n' "$click" | wc -l)" == 1 ]]
[[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_supervised_publication_click_origin')" == 1 ]]
login_sql="SELECT l.company_id,l.department_id,l.actor_user_id,l.command_hash,l.wait_message_id,p.content_revision,
  p.content_hash,p.plan_id,p.plan_version,p.snapshot_hash,JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))
 FROM bk_marketing.marketing_publication_login_origin l
 JOIN bk_agent.agent_supervised_publication_login_origin a ON BINARY l.message_id=BINARY a.message_id
   AND a.company_id=l.company_id AND a.department_id=l.department_id AND BINARY a.actor_id=BINARY CAST(l.actor_user_id AS CHAR)
   AND BINARY a.outbound_hash=BINARY l.command_hash AND BINARY a.wait_message_id=BINARY l.wait_message_id
 JOIN bk_agent.agent_supervised_publication_command c ON c.run_id=a.run_id AND c.request_id=a.request_id
 JOIN bk_agent.agent_supervised_publication_click_origin o ON o.run_id=a.run_id AND o.request_id=a.publish_request_id
 JOIN bk_marketing.marketing_publication_click_origin p ON p.task_id=l.task_id AND p.message_id=l.publish_message_id
   AND BINARY p.message_id=BINARY o.message_id AND p.company_id=o.company_id AND p.department_id=o.department_id
   AND BINARY p.plan_id=BINARY o.plan_id AND p.plan_version=o.plan_version AND p.snapshot_hash=o.snapshot_hash
   AND BINARY p.content_id=BINARY o.content_id AND p.content_revision=o.content_revision AND p.content_hash=o.content_hash
 JOIN bk_marketing.marketing_publication_workflow_receipt r ON r.task_id=l.task_id AND r.message_id=l.message_id
   AND r.command_hash=l.command_hash
 WHERE a.request_id='native-check-login' AND p.admission_kind='WAIT_LOGIN' AND p.attempt_id IS NULL
    AND JSON_UNQUOTE(JSON_EXTRACT(c.outbound_json,'$.payload.decision'))='CHECK_LOGIN'
    AND JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.payload.humanAction'))='marketing.confirm-publish'
    AND BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))=BINARY JSON_UNQUOTE(JSON_EXTRACT(c.response_json,'$.messageId'))"
login="$(sale_mysql_root -e "$login_sql")"
[[ -n "$login" && "$(printf '%s\n' "$login" | wc -l)" == 1 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_login_origin')" == 1 ]]
[[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_supervised_publication_login_origin')" == 1 ]]
restart_sale_mysql
[[ "$(sale_mysql_root -e "$login_sql")" == "$login" ]]
[[ "$(sale_mysql_root -e "$click_sql")" == "$click" ]]
[[ "$(sale_mysql_root -e "$check_sql")" == "$before" ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
echo HANDOFF_SEPARATE_CHECK_LOGIN_ORIGINAL_NATIVE_COLD_OK

