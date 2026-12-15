#!/usr/bin/env bash
# 仅用合成原审批稿及受管 MySQL 检查两个已确认旧图方案的恢复拒绝；不启动 Broker 或外部渠道。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
umask 077
[[ "${BK_LOCAL_OLD_LOGIN_UPGRADE:-0}" == 1 || "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
w="$(mktemp -d /tmp/bk-old-login-image-upgrade.XXXXXXXX)"
logs="${BK_PREPARE_DUAL_LOG_DIR:-$(mktemp -d /tmp/bk-old-login-image-upgrade-logs.XXXXXXXX)}"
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
id="native-previous-image-$$"
mvn="${MAVEN_BIN:-mvn}"
"$mvn" -B -ntp "$@" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=LocalDraftProviderClasspathTest "-DlocalDraftRehearsalId=$id" test >"$logs/marketing-compile.log" 2>&1
BK_PREPARE_ORIGIN_MYSQL_PORT="$mysql_port" BK_PREPARE_ORIGIN_MYSQL_SECRET="$password" BK_PREPARE_ORIGIN_FIXTURE="$marker" \
    BK_TEST_LOGIN_IMAGE_UPGRADE=1 "$mvn" -B -ntp "$@" -pl agent-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=SupervisedPublicationLocalRehearsalTest#signedNativePrepareMatchesAgentAndMarketingReceipts \
    "-DlocalPublicationRehearsalId=$id" -DlocalNativePrepareOrigin=true test >"$logs/dual-test.log" 2>&1
# 两个站内合成主体各只消耗自己的原确认；新版图库不得改两件旧稿、旧房源或另一人的回执。
snapshot() {
  sale_mysql_root -e "
  SELECT o.actor_user_id,o.plan_id,o.plan_version,o.snapshot_hash,o.content_id,o.content_revision,o.content_hash,
         SHA2(r.result_json,256),SHA2(e.result_json,256),SHA2(d.draft_json,256),SHA2(d.listing_snapshot_json,256)
  FROM bk_marketing.marketing_publication_click_origin o
  JOIN bk_marketing.marketing_publication_workflow_receipt r ON r.task_id=o.task_id AND r.message_id=o.message_id
  JOIN bk_agent.agent_supervised_publication_command a ON a.run_id IN ('native-upgrade-owner','native-upgrade-member')
    AND a.request_id='late-restore' AND BINARY JSON_UNQUOTE(JSON_EXTRACT(a.outbound_json,'$.inReplyTo')) =
        BINARY JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))
  JOIN bk_marketing.marketing_publication_workflow_receipt e ON e.task_id=o.task_id
    AND BINARY e.message_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(a.outbound_json,'$.messageId'))
  JOIN bk_marketing.marketing_workflow_draft d0 ON BINARY d0.content_id=BINARY o.content_id
    AND d0.current_revision=o.content_revision AND d0.owner_user_id=o.actor_user_id
  JOIN bk_marketing.marketing_workflow_draft_revision d ON d.content_id=d0.content_id AND d.revision_no=d0.current_revision
  WHERE o.admission_kind='WAIT_LOGIN' AND o.attempt_id IS NULL AND o.content_revision=1
    AND JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.payload.code'))='PLAN_VERSION_CONFLICT'
  ORDER BY o.actor_user_id;"
}
verify_gallery() {
  [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
  [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_login_origin')" == 0 ]]
  [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_image_upgrade WHERE image_revision=2')" == 1 ]]
  [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_draft_image_publication_history WHERE image_revision=1 AND owner_user_id=41')" == 1 ]]
  [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_draft_image_publication WHERE image_revision=2 AND owner_user_id=41')" == 1 ]]
  [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_draft_image_share WHERE share_scope='COMPANY' AND scope_id=11")" == 1 ]]
}
before="$(snapshot)"
[[ "$(printf '%s\n' "$before" | wc -l)" == 2 ]]
verify_gallery
echo 'NATIVE_OLD_WAIT_LOGIN_BOTH_SIGNED_TWO_ORIGINAL_RECEIPTS_WARM_OK'
restart_sale_mysql
[[ "$(snapshot)" == "$before" ]]
verify_gallery
echo 'NATIVE_OLD_WAIT_LOGIN_BOTH_SIGNED_TWO_ORIGINAL_RECEIPTS_MYSQL_COLD_OK'
