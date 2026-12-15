#!/usr/bin/env bash
# 仅用合成原审批稿及受管 MySQL 检查发布准备留痕；Transport 为测试替身，从不调用渠道。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
umask 077
[[ "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
w="$(mktemp -d /tmp/bk-pub-origin.XXXXXXXX)"
logs="${BK_PREPARE_ORIGIN_LOG_DIR:-$(mktemp -d /tmp/bk-pub-origin-logs.XXXXXXXX)}"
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
sale_mysql_root bk_agent <<SQL
CREATE USER 'bk_prepare_origin_probe'@'127.0.0.1' IDENTIFIED BY '$password';
GRANT SELECT,INSERT,UPDATE ON bk_agent.agent_supervised_publication_workflow TO 'bk_prepare_origin_probe'@'127.0.0.1';
GRANT SELECT,INSERT,UPDATE ON bk_agent.agent_supervised_publication_command TO 'bk_prepare_origin_probe'@'127.0.0.1';
CREATE TABLE bk_prepare_origin_fixture(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_prepare_origin_fixture VALUES ('$marker');
GRANT SELECT ON bk_agent.bk_prepare_origin_fixture TO 'bk_prepare_origin_probe'@'127.0.0.1';
SQL
BK_PREPARE_ORIGIN_MYSQL_PORT="$mysql_port" BK_PREPARE_ORIGIN_MYSQL_SECRET="$password" BK_PREPARE_ORIGIN_FIXTURE="$marker" \
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl agent-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=SupervisedPublicationCoordinatorTest#nativePreparePersistsOriginalAdmissionAndPlan test >"$logs/native-test.log" 2>&1
check_sql="SELECT prepare_actor_id,prepare_company_id,prepare_department_id,input_hash,
             prepare_outbound_hash,JSON_UNQUOTE(JSON_EXTRACT(response_json,'$.payload.view.ref.planId'))
 FROM agent_supervised_publication_command WHERE request_id='prepare-1' AND prepare_company_id=11
 AND CHAR_LENGTH(prepare_outbound_hash)=64
 AND JSON_EXTRACT(outbound_json,'$.payload.approvedDraft.revision')=3
 AND JSON_UNQUOTE(JSON_EXTRACT(response_json,'$.status'))='WAITING_HUMAN'"
before="$(sale_mysql_root bk_agent -e "$check_sql")"
[[ -n "$before" && "$before" == *plan-1 && "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_supervised_publication_command')" == 1 ]]
# 只在独立夹具尝试破坏来源；实际 MySQL 必须拒绝缺字段。
if sale_mysql_root bk_agent -e "UPDATE agent_supervised_publication_command SET prepare_actor_id=NULL" >"$logs/rejected.log" 2>&1; then
    exit 1
fi
grep -q 'chk_agent_publication_prepare_origin' "$logs/rejected.log"
restart_sale_mysql
[[ "$(sale_mysql_root bk_agent -e "$check_sql")" == "$before" ]]
echo HANDOFF_AGENT_PREPARE_ORIGIN_NATIVE_COLD_OK

