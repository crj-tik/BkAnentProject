#!/usr/bin/env bash
# 专用回环 MySQL 中验证 Agent 原归属或本人待恢复索引，不连业务服务、不触发真实执行。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
umask 077
[[ "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
w="$(mktemp -d /tmp/bk-handoff-recovery.XXXXXXXX)"
logs="${BK_RECOVERY_EVIDENCE_LOG_DIR:-$(mktemp -d /tmp/bk-handoff-recovery-logs.XXXXXXXX)}"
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
native_listing=false
native_customer=false
native_auth=false
native_internal=false
source "$root/scripts/verification/packaged-sale-native-mysql.sh"
start_sale_mysql > "$logs/manifest-probe.log"
cat "$logs/manifest-probe.log"
password="$(openssl rand -hex 32)"
marker="$(openssl rand -hex 32)"
sale_mysql_root bk_agent <<SQL
CREATE USER 'bk_recovery_evidence_probe'@'127.0.0.1' IDENTIFIED BY '$password';
GRANT SELECT,INSERT,UPDATE ON bk_agent.agent_supervised_draft_workflow TO 'bk_recovery_evidence_probe'@'127.0.0.1';
GRANT SELECT,INSERT,UPDATE ON bk_agent.agent_supervised_draft_command TO 'bk_recovery_evidence_probe'@'127.0.0.1';
GRANT SELECT,INSERT ON bk_agent.agent_supervised_draft_exchange TO 'bk_recovery_evidence_probe'@'127.0.0.1';
GRANT SELECT,INSERT ON bk_agent.agent_supervised_draft_command_origin TO 'bk_recovery_evidence_probe'@'127.0.0.1';
CREATE TABLE bk_recovery_evidence_probe(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_recovery_evidence_probe VALUES ('$marker');
GRANT SELECT ON bk_agent.bk_recovery_evidence_probe TO 'bk_recovery_evidence_probe'@'127.0.0.1';
SQL
# 原命令账本有运行、经办、请求与租约，但没有可信的原公司、部门或确切业务稿版列。
scope_columns="$(sale_mysql_root -e "SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema='bk_agent' AND table_name IN ('agent_supervised_draft_workflow','agent_supervised_draft_command')
  AND column_name IN ('company_id','department_id','owner_department_id','draft_id','draft_revision')")"
[[ "$scope_columns" == '0' ]]
echo 'HANDOFF_RECOVERY_MYSQL_ORIGINAL_ORG_AND_DRAFT_COLUMNS_ABSENT'
scenario=signedPersonalRecoveryUsesOriginalCommandAndLeaseButDoesNotProveOriginalDepartment
success=HANDOFF_RECOVERY_MYSQL_PERSONAL_SCOPE_ONLY_OK
if [[ "${BK_COMMAND_ORIGIN_ONLY:-0}" == 1 ]]; then
    scenario=signedAdmissionWritesOneImmutableOriginWithoutBackfillingOldCommands
    success=HANDOFF_NEW_COMMAND_ORIGIN_MYSQL_ATOMIC_OK
fi
BK_RECOVERY_EVIDENCE_MYSQL_PORT="$mysql_port" BK_RECOVERY_EVIDENCE_MYSQL_SECRET="$password" \
    BK_RECOVERY_EVIDENCE_MYSQL_MARKER="$marker" "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl agent-service -am \
    -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=SupervisedDraftRecoveryHandoffEvidenceTest#$scenario" test \
    > "$logs/native-recovery-evidence.log" 2>&1
grep -Fx "$success" "$logs/native-recovery-evidence.log"
if [[ "${BK_COMMAND_ORIGIN_ONLY:-0}" == 1 ]]; then
    snapshot_query="SELECT CONCAT_WS(':',run_id,request_id,actor_id,company_id,department_id,permission_revision,credential_epoch,admitted_ms)
                    FROM agent_supervised_draft_command_origin ORDER BY run_id,request_id"
    before="$(sale_mysql_root bk_agent -e "$snapshot_query")"
    [[ "$before" == fixture-origin-concurrent:fixture-origin-command:41:11:8:1:0:* ]]
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root bk_agent -e "$snapshot_query")" == "$before" ]]
    echo 'HANDOFF_NEW_COMMAND_ORIGIN_MYSQL_COLD_READ_OK'
fi
