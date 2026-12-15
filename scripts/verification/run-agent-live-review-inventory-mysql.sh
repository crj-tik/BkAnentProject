#!/usr/bin/env bash
# 独占合成回环库；不打开 Agent 业务入口、不启动调用或外发。
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
[[ -n "${BK_AGENT_WAITING_ENUM_LOG_DIR:-}" ]] || exit 64
if ps -eo comm= | grep -qx mysqld; then exit 64; fi
root="$PWD"
logs="$BK_AGENT_WAITING_ENUM_LOG_DIR"
mkdir -p "$logs"
w="$(mktemp -d /tmp/bk-agent-waiting-proof.XXXXXXXX)"
sale_mysql_pid=
agent_pid=
marketing_pid=
cleanup() {
    for pid in "$agent_pid" "$marketing_pid"; do
        if [[ -n "$pid" ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
    done
    if [[ -n "$sale_mysql_pid" ]]; then
        "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$mysql_port" -uroot shutdown >/dev/null 2>&1 || kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" || true
    fi
    rm -rf -- "$w"
}
trap cleanup EXIT
native_listing=false; native_customer=false; native_auth=false; native_internal=false
source "$root/scripts/verification/packaged-sale-native-mysql.sh"
start_sale_mysql >"$logs/manifest-probe.log"
cat "$logs/manifest-probe.log"
password="$(openssl rand -hex 32)"
marker="$(openssl rand -hex 32)"
sale_mysql_root bk_agent <<SQL
CREATE USER 'bk_recovery_evidence_probe'@'127.0.0.1' IDENTIFIED BY '$password';
GRANT SELECT,INSERT,UPDATE ON bk_agent.agent_supervised_draft_workflow TO 'bk_recovery_evidence_probe'@'127.0.0.1';
GRANT SELECT,INSERT,UPDATE ON bk_agent.agent_supervised_draft_command TO 'bk_recovery_evidence_probe'@'127.0.0.1';
GRANT SELECT ON bk_agent.agent_supervised_draft_exchange TO 'bk_recovery_evidence_probe'@'127.0.0.1';
GRANT SELECT,INSERT ON bk_agent.agent_supervised_draft_command_origin TO 'bk_recovery_evidence_probe'@'127.0.0.1';
CREATE TABLE bk_recovery_evidence_probe(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_recovery_evidence_probe VALUES ('$marker');
GRANT SELECT ON bk_agent.bk_recovery_evidence_probe TO 'bk_recovery_evidence_probe'@'127.0.0.1';
SQL
sale_mysql_root bk_marketing <<SQL
CREATE USER 'bk_handoff_material_probe'@'127.0.0.1' IDENTIFIED BY '$password';
GRANT SELECT,INSERT,UPDATE ON bk_marketing.* TO 'bk_handoff_material_probe'@'127.0.0.1';
CREATE TABLE bk_handoff_material_probe_marker(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_handoff_material_probe_marker VALUES ('$marker');
SQL
mkdir -p "$w/bridge" "$w/marketing"
tar --exclude='./.git' --exclude='./.work' --exclude='./runtime-logs' --exclude='*/target' -cf - . | tar -xf - -C "$w/marketing"
export BK_AGENT_WAITING_ENUM_BRIDGE="$w/bridge"
export BK_RECOVERY_EVIDENCE_MYSQL_PORT="$mysql_port" BK_RECOVERY_EVIDENCE_MYSQL_SECRET="$password" BK_RECOVERY_EVIDENCE_MYSQL_MARKER="$marker"
export BK_HANDOFF_MATERIAL_TEST_PORT="$mysql_port" BK_HANDOFF_MATERIAL_TEST_SECRET="$password" BK_HANDOFF_MATERIAL_TEST_MARKER="$marker"
maven="${MAVEN_BIN:-mvn}"
"$maven" -B -ntp "$@" -o -pl agent-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    '-Dtest=SupervisedDraftRecoveryHandoffEvidenceTest#liveReviewEnumerationUsesIndependentSignedOriginalRows' test >"$logs/agent.log" 2>&1 &
agent_pid=$!
"$maven" -B -ntp "$@" -o -f "$w/marketing/pom.xml" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    '-Dtest=MarketingHandoffMaterialCutTest#nativeAgentWaitingInventoryPreservesUnprovenAndLocalPrivateImages' test >"$logs/marketing.log" 2>&1 &
marketing_pid=$!
# 有失败就结束另一侧等待，避免留下其它实例占用。
status=0
wait -n "$agent_pid" "$marketing_pid" || status=$?
if [[ "$status" != 0 ]]; then exit "$status"; fi
wait "$agent_pid"
wait "$marketing_pid"
agent_pid=; marketing_pid=
grep -Fx HANDOFF_AGENT_LIVE_REVIEW_NATIVE_SCOPE_AND_PRIVACY_OK "$logs/agent.log"
grep -Fx HANDOFF_AGENT_LIVE_REVIEW_REAL_BOARD_PARTIAL_OK "$logs/marketing.log"
# 冷读对比摘要快照，不打印命令、会话、内容或凭证。
sql="SELECT SHA2(CONCAT((SELECT GROUP_CONCAT(CONCAT_WS('|',actor_id,company_id,department_id,request_id) ORDER BY request_id) FROM agent_supervised_draft_command_origin),
    (SELECT GROUP_CONCAT(SHA2(CONCAT_WS('|',state_json,approval_id,approval_expires_ms),256) ORDER BY run_id) FROM agent_supervised_draft_workflow)),256)"
before="$(sale_mysql_root bk_agent -e "$sql")"
[[ "$before" =~ ^[a-f0-9]{64}$ ]]
[[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_supervised_draft_exchange')" == 0 ]]
restart_sale_mysql >"$logs/restart.log"
[[ "$(sale_mysql_root bk_agent -e "$sql")" == "$before" ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_work_receipt')" == 0 ]]
echo HANDOFF_AGENT_LIVE_REVIEW_ORIGINAL_COLD_READ_NO_WRITES_OK
