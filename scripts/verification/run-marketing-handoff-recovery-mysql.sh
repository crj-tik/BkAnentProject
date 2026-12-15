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
if [[ "${BK_SAVE_LINEAGE_BRIDGE_ONLY:-0}" == 1 || "${BK_SIGNED_RECOVERY_INVENTORY_ONLY:-0}" == 1 ]]; then
    sale_mysql_root bk_marketing <<SQL
CREATE USER 'bk_save_lineage_probe'@'127.0.0.1' IDENTIFIED BY '$password';
GRANT SELECT,INSERT,UPDATE ON bk_marketing.* TO 'bk_save_lineage_probe'@'127.0.0.1';
GRANT DELETE ON bk_marketing.a2a_request_nonce TO 'bk_save_lineage_probe'@'127.0.0.1';
GRANT DELETE ON bk_marketing.a2a_task_execution_reservation TO 'bk_save_lineage_probe'@'127.0.0.1';
CREATE TABLE bk_save_lineage_probe(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_save_lineage_probe VALUES ('$marker');
SQL
    mkdir -p "$w/lineage"
    export BK_SAVE_LINEAGE_BRIDGE_DIR="$w/lineage"
    export BK_RECOVERY_EVIDENCE_MYSQL_PORT="$mysql_port" BK_RECOVERY_EVIDENCE_MYSQL_SECRET="$password" \
        BK_RECOVERY_EVIDENCE_MYSQL_MARKER="$marker"
    export BK_SAVE_LINEAGE_MYSQL_PORT="$mysql_port" BK_SAVE_LINEAGE_MYSQL_SECRET="$password" \
        BK_SAVE_LINEAGE_MYSQL_MARKER="$marker"
    # 两套 Maven 顺序构建各用独立源码树，避免定制 SDK 的生成目录相互覆盖。
    mkdir -p "$w/marketing-src"
    git ls-files --cached --others --exclude-standard -z | tar --null -T - -cf - \
        | tar -xf - -C "$w/marketing-src"
    # 通过闸门交付同一组真实业务信封；仅模拟 Listing 依赖与 Marketing 回包丢失。
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl agent-service -am -Dsurefire.failIfNoSpecifiedTests=false \
        "-Dtest=SupervisedDraftRecoveryHandoffEvidenceTest#nativeAgentKeepsOriginalContinuationWhenMarketingSavedButResponseWasLost" \
        test > "$logs/native-agent-save-lineage.log" 2>&1 &
    agent_test=$!
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -f "$w/marketing-src/pom.xml" -pl marketing-content-service -am \
        -Dsurefire.failIfNoSpecifiedTests=false \
        "-Dtest=MarketingDraftWorkflowTest#nativeMarketingReceivesExactAgentCommandAndWritesTrustedSaveLineage" \
        test > "$logs/native-marketing-save-lineage.log" 2>&1 &
    marketing_test=$!
    agent_result=0
    marketing_result=0
    wait "$agent_test" || agent_result=$?
    wait "$marketing_test" || marketing_result=$?
    [[ "$agent_result" == 0 && "$marketing_result" == 0 ]]
    grep -Fx HANDOFF_MARKETING_EXACT_SAVE_LINEAGE_OK "$logs/native-marketing-save-lineage.log"
    grep -Fx HANDOFF_AGENT_EXACT_SAVE_UNKNOWN_RESULT_OK "$logs/native-agent-save-lineage.log"
    if [[ "${BK_SIGNED_RECOVERY_INVENTORY_ONLY:-0}" == 1 ]]; then
        grep -Fx HANDOFF_MARKETING_SIGNED_RECOVERY_INVENTORY_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_CLOSURE_DIAGNOSTIC_SEPARATE_SOURCES_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_AGENT_SAVE_LINKED_TO_ONE_ARCHIVED_WORKFLOW_DRAFT_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_WORKFLOW_DRAFT_TWO_REAL_RECEIPTS_AND_REVIEW_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_WORKFLOW_DRAFT_AUTHOR_COMPLETE_SCAN_WITH_LEGACY_GAP_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_AGENT_THREE_DECISIONS_LINKED_TO_EXACT_ARCHIVED_DRAFTS_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_AGENT_ORIGINAL_SCOPE_RECOVERY_INVENTORY_OK "$logs/native-agent-save-lineage.log"
        grep -Fx HANDOFF_AGENT_EXACT_RETURN_UNKNOWN_RESULT_OK "$logs/native-agent-save-lineage.log"
        grep -Fx HANDOFF_AGENT_EXACT_APPROVAL_UNKNOWN_RESULT_OK "$logs/native-agent-save-lineage.log"
        grep -Fx HANDOFF_MARKETING_EXACT_APPROVAL_RECEIPT_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_AGENT_EXACT_KEEP_UNKNOWN_RESULT_OK "$logs/native-agent-save-lineage.log"
        grep -Fx HANDOFF_MARKETING_EXACT_KEEP_RECEIPT_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_MARKETING_EXACT_RETURN_RECEIPT_OK "$logs/native-marketing-save-lineage.log"
        if [[ "${BK_FULL_AGENT_INFLIGHT_ENUM:-0}" == 1 ]]; then
            grep -Fx HANDOFF_AGENT_INFLIGHT_COMPLETE_SOURCE_EXACT_ANONYMOUS_OK "$logs/native-agent-save-lineage.log"
            grep -Fx HANDOFF_AGENT_INFLIGHT_NATIVE_RECEIPT_RECONCILED_PARTIAL_OK "$logs/native-marketing-save-lineage.log"
        fi
    fi
    # 冷读只导出确切引用和版本，不导出原命令或返回正文。
    exact_sql="SELECT m.task_id,m.request_id,m.company_id,m.department_id,m.continuation_id,
            m.result_message_id,m.content_id,m.revision_no,m.content_hash
        FROM bk_marketing.marketing_workflow_draft_save_lineage m
        JOIN bk_agent.agent_supervised_draft_command_origin o ON BINARY o.run_id=BINARY m.run_id
          AND BINARY o.request_id=BINARY m.request_id AND o.company_id=m.company_id AND o.department_id=m.department_id
          AND o.actor_id=CAST(m.owner_user_id AS CHAR)
        JOIN bk_agent.agent_supervised_draft_command c ON c.run_id=o.run_id AND c.request_id=o.request_id
        JOIN bk_agent.agent_supervised_draft_workflow w ON w.run_id=o.run_id AND w.active_request_id=o.request_id
        JOIN bk_marketing.marketing_workflow_draft_receipt t ON t.task_id=m.task_id AND t.request_message_id=m.continuation_id
        JOIN bk_marketing.marketing_workflow_draft_revision v ON v.content_id=m.content_id AND v.revision_no=m.revision_no
          AND v.content_hash=m.content_hash
        WHERE c.result_json IS NULL AND JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.status'))='RECOVERY_REQUIRED'
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.root.messageId'))=BINARY m.task_id
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.call.request.messageId'))=BINARY m.continuation_id
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(t.result_json,'$.messageId'))=BINARY m.result_message_id"
    before="$(sale_mysql_root -e "$exact_sql")"
    [[ -n "$before" && "$(printf '%s\n' "$before" | wc -l)" == 1 ]]
    if [[ "${BK_SIGNED_RECOVERY_INVENTORY_ONLY:-0}" == 1 ]]; then
        workflow_receipt_sql="SELECT work_ref,cut_version,assignment_version,duty_version,receiver_id,item_digest,request_key,receipt_ref,received_at
          FROM bk_marketing.marketing_handoff_work_receipt
          WHERE item_kind='WORKFLOW_DRAFT' AND receiver_id=42 AND receipt_ref IS NOT NULL ORDER BY work_ref"
        workflow_receipts_before="$(sale_mysql_root -e "$workflow_receipt_sql")"
        [[ "$(printf '%s\n' "$workflow_receipts_before" | wc -l)" == 2 ]]
        review_sql="SELECT o.run_id,o.request_id,a.task_id,a.decision_id,a.approval_id,
                       JSON_UNQUOTE(JSON_EXTRACT(t.result_json,'$.messageId')),v.content_id,v.revision_no,v.content_hash
                    FROM bk_agent.agent_supervised_draft_command_origin o
                    JOIN bk_agent.agent_supervised_draft_command c ON c.run_id=o.run_id AND c.request_id=o.request_id
                    JOIN bk_agent.agent_supervised_draft_workflow w ON w.run_id=o.run_id AND w.active_request_id=o.request_id
                    JOIN bk_marketing.marketing_workflow_draft_audit a ON a.owner_user_id=CAST(o.actor_id AS UNSIGNED)
                        AND BINARY a.task_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.root.messageId'))
                        AND BINARY a.decision_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.call.request.messageId'))
                    JOIN bk_marketing.marketing_workflow_draft_receipt t ON t.task_id=a.task_id AND t.request_message_id=a.request_message_id
                    JOIN bk_marketing.marketing_workflow_draft_revision v
                        ON v.content_id=JSON_UNQUOTE(JSON_EXTRACT(a.details_json,'$.decision.subject.resourceId'))
                        AND v.revision_no=CAST(JSON_UNQUOTE(JSON_EXTRACT(a.details_json,'$.decision.subject.revision')) AS UNSIGNED)
                        AND v.content_hash=JSON_UNQUOTE(JSON_EXTRACT(a.details_json,'$.authenticatedReturnScope.contentHash'))
                    WHERE o.run_id='handoff-return-bridge' AND o.request_id='handoff-return-original'
                        AND c.result_json IS NULL AND a.event_kind='HUMAN_DECISION'
                        AND o.company_id=CAST(JSON_EXTRACT(a.details_json,'$.authenticatedReturnScope.company') AS UNSIGNED)
                        AND o.department_id=CAST(JSON_EXTRACT(a.details_json,'$.authenticatedReturnScope.department') AS UNSIGNED)
                        AND BINARY JSON_UNQUOTE(JSON_EXTRACT(t.result_json,'$.inReplyTo'))=BINARY a.decision_id
                        AND JSON_UNQUOTE(JSON_EXTRACT(t.result_json,'$.payload.code'))='DRAFT_RETURNED'"
        approval_sql="SELECT o.run_id,o.request_id,a.request_message_id, f.request_message_id,p.approval_id,
                       p.content_id,p.revision_no,JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.messageId'))
          FROM bk_agent.agent_supervised_draft_command_origin o
          JOIN bk_agent.agent_supervised_draft_command c ON c.run_id=o.run_id AND c.request_id=o.request_id
          JOIN bk_agent.agent_supervised_draft_workflow w ON w.run_id=o.run_id AND w.active_request_id=o.request_id
          JOIN bk_marketing.marketing_workflow_draft_audit a ON BINARY a.task_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.root.messageId'))
             AND a.owner_user_id=CAST(o.actor_id AS UNSIGNED) AND a.event_kind='HUMAN_DECISION'
          JOIN bk_marketing.marketing_workflow_draft_audit f ON f.task_id=a.task_id AND f.owner_user_id=a.owner_user_id
             AND f.event_kind='APPROVAL_FINALIZED' AND BINARY JSON_UNQUOTE(JSON_EXTRACT(f.details_json,'$.decisionId'))=BINARY a.decision_id
             AND BINARY f.request_message_id=BINARY JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.call.request.messageId'))
          JOIN bk_marketing.marketing_workflow_draft_receipt r ON r.task_id=f.task_id AND r.request_message_id=f.request_message_id
          JOIN bk_marketing.marketing_workflow_draft_approval p ON p.approval_id=a.approval_id AND p.task_id=f.task_id
             AND p.owner_user_id=a.owner_user_id
          WHERE o.run_id='handoff-approve-bridge' AND o.request_id='handoff-approve-original' AND c.result_json IS NULL
             AND JSON_UNQUOTE(JSON_EXTRACT(w.state_json,'$.status'))='RECOVERY_REQUIRED'
             AND JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.status'))='SUCCEEDED'"
        approval_before="$(sale_mysql_root -e "$approval_sql")"
        [[ -n "$approval_before" && "$(printf '%s\n' "$approval_before" | wc -l)" == 1 ]]
        keep_sql="SELECT v.*,k.decision_id,keep_notice.request_message_id
          FROM (${approval_sql//handoff-approve/handoff-keep}) v(run_id,request_id,review_id,final_id,approval_id,content_id,revision_no,receipt_id)
          JOIN bk_marketing.marketing_workflow_draft_audit f ON f.request_message_id=v.final_id
             AND f.event_kind='APPROVAL_FINALIZED'
          JOIN bk_marketing.marketing_workflow_draft_audit k ON k.task_id=f.task_id AND k.event_kind='HUMAN_DECISION'
             AND k.decision_id=JSON_UNQUOTE(JSON_EXTRACT(f.details_json,'$.priceDecisionId'))
             AND JSON_UNQUOTE(JSON_EXTRACT(k.details_json,'$.decision.decision'))='KEEP_DRAFT_PRICE'
          JOIN bk_marketing.marketing_workflow_draft_audit keep_notice ON keep_notice.task_id=k.task_id AND keep_notice.event_kind='PRICE_NOTICE'
             AND keep_notice.request_message_id=JSON_UNQUOTE(JSON_EXTRACT(k.details_json,'$.authenticatedPriceScope.noticeRequest'))
          JOIN bk_marketing.marketing_workflow_draft_audit retained ON retained.task_id=f.task_id
             AND retained.event_kind='PRICE_RETAINED' AND retained.request_message_id=f.request_message_id"
        keep_before="$(sale_mysql_root -e "$keep_sql")"
        [[ -n "$keep_before" && "$(printf '%s\n' "$keep_before" | wc -l)" == 1 ]]
        review_before="$(sale_mysql_root -e "$review_sql")"
        [[ -n "$review_before" && "$(printf '%s\n' "$review_before" | wc -l)" == 1 ]]
    fi
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root -e "$exact_sql")" == "$before" ]]
    echo HANDOFF_EXACT_SAVE_LINEAGE_MYSQL_COLD_OK
    if [[ "${BK_SIGNED_RECOVERY_INVENTORY_ONLY:-0}" == 1 ]]; then
        [[ "$(sale_mysql_root -e "$review_sql")" == "$review_before" ]]
        echo HANDOFF_EXACT_RETURN_RECEIPT_MYSQL_COLD_OK
        [[ "$(sale_mysql_root -e "$approval_sql")" == "$approval_before" ]]
        echo HANDOFF_EXACT_APPROVAL_RECEIPT_MYSQL_COLD_OK
        [[ "$(sale_mysql_root -e "$keep_sql")" == "$keep_before" ]]
        echo HANDOFF_EXACT_KEEP_RECEIPT_MYSQL_COLD_OK
        [[ "$(sale_mysql_root -e "$workflow_receipt_sql")" == "$workflow_receipts_before" ]]
        echo HANDOFF_WORKFLOW_DRAFT_RECEIPTS_MYSQL_COLD_OK
        grep -Fx HANDOFF_MARKETING_PENDING_REVIEW_TRUE_CASE_WARM_MISSING_ACK_OK "$logs/native-marketing-save-lineage.log"
        "${MAVEN_BIN:-mvn}" -B -ntp "$@" -f "$w/marketing-src/pom.xml" -pl marketing-content-service -am \
            -Dsurefire.failIfNoSpecifiedTests=false \
            "-Dtest=MarketingDraftWorkflowTest#nativePendingReviewCaseSurvivesColdRestartWithoutReceipt" \
            test > "$logs/native-marketing-pending-review-cold.log" 2>&1
        grep -Fx HANDOFF_MARKETING_PENDING_REVIEW_TRUE_CASE_MYSQL_COLD_OK "$logs/native-marketing-pending-review-cold.log"
        grep -Fx HANDOFF_MARKETING_PENDING_IMAGE_SIGNED_SELECTION_AND_DERIVATION_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_MARKETING_PENDING_IMAGE_ORIGINAL_DERIVATION_MYSQL_COLD_OK "$logs/native-marketing-pending-review-cold.log"
        grep -Fx HANDOFF_MARKETING_PENDING_REVIEW_EXACT_RECEIVER_ONLY_ONE_ACK_OK "$logs/native-marketing-save-lineage.log"
        grep -Fx HANDOFF_MARKETING_PENDING_REVIEW_SAME_RECEIPT_MYSQL_COLD_OK "$logs/native-marketing-pending-review-cold.log"
    fi
    exit 0
fi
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
