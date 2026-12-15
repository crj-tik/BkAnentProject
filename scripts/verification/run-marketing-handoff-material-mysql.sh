#!/usr/bin/env bash
# 同一专用 MySQL 冷启前后回读真实素材快照；不启动业务服务或消息队列。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
p="$root/scripts/verification"
umask 077
[[ "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
w="$(mktemp -d /tmp/bk-handoff-material.XXXXXXXX)"
logs="${BK_HANDOFF_MATERIAL_LOG_DIR:-$(mktemp -d /tmp/bk-handoff-material-logs.XXXXXXXX)}"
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
source "$p/packaged-sale-native-mysql.sh"
v1_history="${BK_V1_HISTORY_MIGRATION:-0}"
[[ "$v1_history" == 0 || ( "$v1_history" == 1 && "${BK_SITE_SIGNED_LOSS_ONLY:-0}" == 1 ) ]] || exit 64
if [[ "$v1_history" == 1 || "${BK_HANDOFF_LISTING_MQ_ATTEMPT_RECEIPT_ONLY:-0}" == 1 || "${BK_HANDOFF_CASE_MQ_ATTEMPT_RECEIPT_ONLY:-0}" == 1 \
    || "${BK_HANDOFF_QUEUE_LOSS_RECEIPT_ONLY:-0}" == 1 || "${BK_HANDOFF_LISTING_WAIT_RECEIPT_ONLY:-0}" == 1 \
    || "${BK_HANDOFF_CASE_WAIT_RECEIPT_ONLY:-0}" == 1 ]]; then
    cutoff=2130
    if [[ "${BK_HANDOFF_CASE_MQ_ATTEMPT_RECEIPT_ONLY:-0}" == 1 ]]; then cutoff=2150; fi
    if [[ "${BK_HANDOFF_QUEUE_LOSS_RECEIPT_ONLY:-0}" == 1 ]]; then cutoff=2160; fi
    if [[ "${BK_HANDOFF_LISTING_WAIT_RECEIPT_ONLY:-0}" == 1 ]]; then cutoff=2180; fi
    if [[ "${BK_HANDOFF_CASE_WAIT_RECEIPT_ONLY:-0}" == 1 ]]; then
        cutoff=2190
        if [[ "${BK_HANDOFF_GROUP_WAIT_RECEIPT:-0}" == 1 ]]; then cutoff=2200; fi
    fi
    if [[ "$v1_history" == 1 ]]; then cutoff=2220; fi
    # 在未升级的管理清单上先写旧回执；真实升级再运行当前清单，不改历史文件或校验值。
    prior_root="$w/before-listing-receipts"
    mkdir -p "$prior_root/docker/mysql"
    ln -s "$root/sql" "$prior_root/sql"
    ln -s "$root/scripts" "$prior_root/scripts"
    ln -s "$root/docker/mysql/checks" "$prior_root/docker/mysql/checks"
    awk -v cutoff="$cutoff" -F '\t' '$1 !~ /^[0-9]+$/ || $1 < cutoff' "$root/docker/mysql/init-manifest.tsv" \
        > "$prior_root/docker/mysql/init-manifest.tsv"
    current_root="$root"
    root="$prior_root"
    start_sale_mysql > "$logs/manifest-probe.log"
    root="$current_root"
else
    start_sale_mysql > "$logs/manifest-probe.log"
fi
cat "$logs/manifest-probe.log"
if [[ "${BK_HANDOFF_CUT_GROUP_QUEUE_LOSS_ONLY:-0}" == 1 || "${BK_HANDOFF_CUT_SINGLE_QUEUE_LOSS_ONLY:-0}" == 1 \
    || "${BK_HANDOFF_TRADE_ORIGINAL_SCOPE_ONLY:-0}" == 1 ]]; then
    case_test='signedGroupEvidenceRequiresExactWireAndDoesNotReuseSingleImageRoute'
    result_marker='HANDOFF_GROUP_QUEUE_LOSS_MYSQL_CONSISTENT_READ_OK'
    probe_log="$logs/native-group-queue-loss.log"
    if [[ "${BK_HANDOFF_CUT_SINGLE_QUEUE_LOSS_ONLY:-0}" == 1 ]]; then
        case_test='singleCaseQueueHandoffUsesExactHistoricalImageAndOriginalRights'
        result_marker='HANDOFF_SINGLE_QUEUE_LOSS_MYSQL_EXACT_RECEIPTS_OK'
        probe_log="$logs/native-single-queue-loss.log"
    fi
    if [[ "${BK_HANDOFF_TRADE_ORIGINAL_SCOPE_ONLY:-0}" == 1 ]]; then
        case_test='originalScopeCoversOnlyCurrentUnsubmittedAndReturnedDraftsFromSignedSaveChain'
        result_marker='HANDOFF_TRADE_DRAFT_ORIGINAL_SCOPE_MYSQL_OK'
        probe_log="$logs/native-trade-original-scope.log"
    fi
    # 签名夹具需撤回其临时补授；该账号只在专用本轮 MySQL 创建。
    probe_secret="$(openssl rand -hex 32)"
    sale_mysql_root <<SQL
CREATE USER 'bk_case_group_probe'@'127.0.0.1' IDENTIFIED BY '$probe_secret';
GRANT SELECT, INSERT, UPDATE, DELETE ON bk_marketing.* TO 'bk_case_group_probe'@'127.0.0.1';
SQL
    BK_CASE_GROUP_TEST_PORT="$mysql_port" BK_CASE_GROUP_TEST_SECRET="$probe_secret" \
        "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
        "-Dtest=TradeMarketingDraftHttpTest#$case_test" test \
        > "$probe_log" 2>&1
    grep -Fx "$result_marker" "$probe_log"
    if [[ "${BK_HANDOFF_TRADE_ORIGINAL_SCOPE_ONLY:-0}" == 1 ]]; then
        scope_sql="SELECT o.draft_id,o.revision,o.actor_user_id,o.company_id,o.department_id,
            HEX(o.content_digest),d.current_revision FROM marketing_trade_draft_original_scope o
            JOIN marketing_trade_draft d ON d.draft_id=o.draft_id AND d.actor_user_id=o.actor_user_id
            JOIN marketing_trade_draft_revision v ON v.draft_id=o.draft_id AND v.revision=o.revision
                AND v.actor_user_id=o.actor_user_id AND v.content_digest=o.content_digest ORDER BY 1,2"
        before="$(sale_mysql_root bk_marketing -e "$scope_sql")"
        [[ -n "$before" && "$(printf '%s\n' "$before" | wc -l)" == 3 ]]
        restart_sale_mysql
        [[ "$(sale_mysql_root bk_marketing -e "$scope_sql")" == "$before" ]]
        printf '%s\n' HANDOFF_TRADE_DRAFT_ORIGINAL_SCOPE_MYSQL_COLD_OK
    fi
    exit 0
fi
# 管理清单已完成；生产库没有此探针用户、随机标记或写权限。
probe_password="$(openssl rand -hex 32)"
probe_marker="$(openssl rand -hex 32)"
sale_mysql_root bk_marketing <<SQL
CREATE USER 'bk_handoff_material_probe'@'127.0.0.1' IDENTIFIED BY '$probe_password';
GRANT SELECT, INSERT, UPDATE ON bk_marketing.* TO 'bk_handoff_material_probe'@'127.0.0.1';
CREATE TABLE bk_handoff_material_probe_marker (nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_handoff_material_probe_marker VALUES ('$probe_marker');
SQL
export BK_HANDOFF_MATERIAL_TEST_PORT="$mysql_port"
export BK_HANDOFF_MATERIAL_TEST_SECRET="$probe_password"
export BK_HANDOFF_MATERIAL_TEST_MARKER="$probe_marker"
maven="${MAVEN_BIN:-mvn}"
test_case() {
    "$maven" -B -ntp "$@" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
        "-Dtest=MarketingHandoffMaterialCutTest#$TEST_CASE" test
}
if [[ "${BK_HANDOFF_LISTING_WAIT_RECEIPT_ONLY:-0}" == 1 ]]; then
    # 在上一版清单留下真实旧类型收据，再验证新类别与旧行可以同时回读。
    TEST_CASE=sameReceiverSignsOnlyCurrentOriginalScopeUnsubmittedAndReturnedTradeDrafts test_case "$@" \
        > "$logs/native-legacy-trade-receipt.log" 2>&1
    grep -Fx HANDOFF_OPEN_TRADE_ORIGINAL_SCOPE_RECEIPTS_MYSQL_OK "$logs/native-legacy-trade-receipt.log"
    old_sql="SELECT receipt_ref,work_ref,item_digest,request_key,receiver_id FROM marketing_handoff_work_receipt
        WHERE receipt_ref IS NOT NULL AND item_kind='TRADE_DRAFT' ORDER BY work_ref"
    old="$(sale_mysql_root bk_marketing -e "$old_sql")"
    [[ -n "$old" && "$(printf '%s\n' "$old" | wc -l)" == 2 ]]
    env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio" \
        BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root" \
        MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade \
        > "$logs/mysql-upgrade.log" 2>&1
    grep -Fx 'Verified marketing-handoff-listing-wait-receipt-20261213-v1' "$logs/mysql-upgrade.log"
    TEST_CASE=waitingListingReceiptRequiresOriginalPlanApprovalAndRightsWithoutSending test_case "$@" \
        > "$logs/native-listing-wait-receipt.log" 2>&1
    grep -Fx HANDOFF_WAITING_LISTING_RECEIPT_MYSQL_OK "$logs/native-listing-wait-receipt.log"
    current_sql="SELECT r.receipt_ref,r.work_ref,r.item_digest,r.request_key,a.attempt_id,a.status,w.stage,w.expires_ms
        FROM marketing_handoff_work_receipt r
        JOIN marketing_publication_plan_image_ref f ON f.plan_id=r.work_ref
        JOIN marketing_publication_workflow w ON w.task_id=f.task_id
        JOIN marketing_publication_delivery_attempt a ON a.task_id=f.task_id AND a.plan_id=f.plan_id
        WHERE r.item_kind='LISTING_WAIT' AND r.receipt_ref IS NOT NULL"
    before="$(sale_mysql_root bk_marketing -e "$current_sql")"
    [[ -n "$before" && "$(printf '%s\n' "$before" | wc -l)" == 1 ]]
    restart_sale_mysql
    [[ "$(sale_mysql_root bk_marketing -e "$old_sql")" == "$old" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$current_sql")" == "$before" ]]
    printf '%s\n' HANDOFF_WAITING_LISTING_AND_LEGACY_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_SITE_SIGNED_LOSS_ONLY:-0}" == 1 ]]; then
    if [[ "$v1_history" == 1 ]]; then export BK_V1_ORIGINAL_HISTORICAL_JSON="$w/v1-history.json"; fi
    "$maven" -B -ntp "$@" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
        -DisolatedSiteRaceMysql=true \
        "-Dtest=PublicationOnSiteDisplayTest#signedLossDetailAndDueWorkerReconcileTheSameDisplayAndReceipt" test \
        > "$logs/native-site-signed-loss.log" 2>&1
    grep -Fx MARKETING_SITE_SIGNED_LOSS_DISPOSITION_MYSQL_OK "$logs/native-site-signed-loss.log"
    # 冷启只读本轮合成站内回执、原截止和图片展示结果，不把缺登记的条目当成下架。
    site_sql="SELECT d.external_id,d.receipt_id,x.image_uuid,x.loss_instant,x.deadline,x.status, x.disposition_evidence,
        i.hidden_at,i.hide_evidence
        FROM marketing_publication_right_loss x
        JOIN marketing_publication_delivery_attempt d ON d.attempt_id=x.attempt_id
        LEFT JOIN marketing_publication_site_image i ON i.attempt_id=x.attempt_id AND i.image_uuid=x.image_uuid
        ORDER BY d.external_id,x.image_uuid"
    before="$(sale_mysql_root bk_marketing -e "$site_sql")"
    [[ "$(printf '%s\n' "$before" | wc -l)" == 2 ]]
    [[ "$before" == *$'\tIMAGE_REMOVED\t'* && "$before" == *$'\tPENDING\t'* ]]
    site_time_sql="SELECT COUNT(*) FROM marketing_publication_right_loss
        WHERE status='IMAGE_REMOVED' AND disposed_at=loss_instant AND disposed_at<deadline"
    [[ "$(sale_mysql_root bk_marketing -e "$site_time_sql")" == 1 ]]
    if [[ "$v1_history" == 1 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_marketing' AND table_name IN ('marketing_publication_work_grant','marketing_v2_publication_application')")" == 0 ]]
        env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio" \
            BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root" \
            MYSQL_ROOT_PASSWORD="$mysql_root_pw" PLATFORM_OPERATIONS_DB_PASSWORD="$(openssl rand -hex 32)" \
            PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD="$(openssl rand -hex 32)" \
            bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade > "$logs/v1-managed-upgrade.log" 2>&1
        grep -Fx 'Verified marketing-publication-work-grant-20261214-v1' "$logs/v1-managed-upgrade.log"
        grep -Fx 'Verified marketing-v2-publication-application-20261214-v1' "$logs/v1-managed-upgrade.log"
    fi
    restart_sale_mysql
    if [[ "$v1_history" == 1 ]]; then
        BK_V1_COLD_AUTH_READ=1 "$maven" -B -ntp "$@" -pl marketing-content-service -am \
            -Dsurefire.failIfNoSpecifiedTests=false -DisolatedSiteRaceMysql=true \
            "-Dtest=PublicationOnSiteDisplayTest#existingV1ReceiptIsReadOnlyAfterV2Migration" test \
            > "$logs/v1-signed-cold.log" 2>&1
        grep -Fx V1_HISTORY_SIGNED_COLD_NO_V2_CREDENTIAL_OK "$logs/v1-signed-cold.log"
    fi
    [[ "$(sale_mysql_root bk_marketing -e "$site_sql")" == "$before" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$site_time_sql")" == 1 ]]
    printf '%s\n' MARKETING_SITE_SIGNED_LOSS_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_SITE_REPLACEMENT_RACE_ONLY:-0}" == 1 ]]; then
    "$maven" -B -ntp "$@" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
        -DisolatedSiteRaceMysql=true \
        "-Dtest=PublicationOnSiteDisplayTest#replacementCommitsAfterWorkerReadsOldSnapshotWithoutHidingTheNewDisplay" test \
        > "$logs/native-site-replacement-race.log" 2>&1
    grep -Fx MARKETING_SITE_REPLACEMENT_COMMIT_FENCE_MYSQL_OK "$logs/native-site-replacement-race.log"
    exit 0
fi
if [[ "${BK_HANDOFF_LOSS_RECIPIENT_ONLY:-0}" == 1 ]]; then
    "$maven" -B -ntp "$@" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
        "-Dtest=PublicationLossWorkerTest#localChannelRevocationDuringAuthStopsNoticeWithoutSilentlyUsingAnotherPermission" test \
        > "$logs/native-loss-recipient.log" 2>&1
    grep -Fx HANDOFF_LOSS_NOTICE_EXACT_GRANT_MYSQL_OK "$logs/native-loss-recipient.log"
    exit 0
fi
if [[ "${BK_HANDOFF_TRANSFER_CHAIN:-0}" == 1 || "${BK_HANDOFF_CASE_WAIT_RECEIPT_ONLY:-0}" == 1 ]]; then
    export BK_HANDOFF_TRANSFER_CHAIN=1
    if [[ "${BK_HANDOFF_CASE_WAIT_RECEIPT_ONLY:-0}" == 1 ]]; then
        env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio" \
            BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root" \
            MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade \
            > "$logs/mysql-case-wait-upgrade.log" 2>&1
        if [[ "${BK_HANDOFF_GROUP_WAIT_RECEIPT:-0}" == 1 ]]; then
            grep -Fx 'Verified marketing-handoff-group-wait-receipt-20261213-v1' "$logs/mysql-case-wait-upgrade.log"
        else
            grep -Fx 'Verified marketing-handoff-case-wait-receipt-20261213-v1' "$logs/mysql-case-wait-upgrade.log"
        fi
    fi
    # 三套账号分离事实读取、仅防重表写入和合成数据准备，不使用生产授权。
    fixture_secret="$(openssl rand -hex 32)"
    read_secret="$(openssl rand -hex 32)"
    nonce_secret="$(openssl rand -hex 32)"
    marker="$(openssl rand -hex 32)"
    sale_mysql_root bk_listing <<SQL
CREATE USER 'bk_transfer_chain_fixture'@'127.0.0.1' IDENTIFIED BY '$fixture_secret';
CREATE USER 'bk_transfer_chain_reader'@'127.0.0.1' IDENTIFIED BY '$read_secret';
CREATE USER 'bk_transfer_chain_nonce'@'127.0.0.1' IDENTIFIED BY '$nonce_secret';
GRANT SELECT, INSERT, UPDATE ON bk_listing.* TO 'bk_transfer_chain_fixture'@'127.0.0.1';
GRANT SELECT ON bk_listing.* TO 'bk_transfer_chain_reader'@'127.0.0.1';
GRANT SELECT, INSERT, DELETE ON bk_listing.a2a_request_nonce TO 'bk_transfer_chain_nonce'@'127.0.0.1';
CREATE TABLE bk_transfer_chain_probe_marker (nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_transfer_chain_probe_marker VALUES ('$marker');
SQL
    BK_TRANSFER_CHAIN_FIXTURE_SECRET="$fixture_secret" BK_TRANSFER_CHAIN_READ_SECRET="$read_secret" \
        BK_TRANSFER_CHAIN_NONCE_SECRET="$nonce_secret" BK_TRANSFER_CHAIN_MARKER="$marker" \
        TEST_CASE=beforeSendCaseAuthorityDistinguishesHistoricalTransferFromCurrentRights \
        test_case -Phandoff-transfer-rehearsal "$@" > "$logs/native-case-transfer-chain.log" 2>&1
    grep -Fx HANDOFF_TRANSFER_CHAIN_MYSQL_OK "$logs/native-case-transfer-chain.log"
    if [[ "${BK_HANDOFF_CASE_WAIT_RECEIPT_ONLY:-0}" == 1 ]]; then
        grep -Fx HANDOFF_CASE_WAIT_RECEIPT_MYSQL_OK "$logs/native-case-transfer-chain.log"
        grep -Fx HANDOFF_CASE_WAIT_AUDIT_MYSQL_OK "$logs/native-case-transfer-chain.log"
        receipt_sql="SELECT r.receipt_ref,r.work_ref,r.item_digest,r.request_key,r.cut_version,r.receiver_id,r.received_at,
            a.draft_id,a.revision,a.owner_user_id FROM marketing_handoff_work_receipt r
            JOIN marketing_case_final_approval a ON a.decision_id=r.work_ref
            WHERE r.item_kind='CASE_WAIT' AND r.receipt_ref IS NOT NULL"
        expected=1
        if [[ "${BK_HANDOFF_GROUP_WAIT_RECEIPT:-0}" == 1 ]]; then
            grep -Fx HANDOFF_GROUP_WAIT_RECEIPT_AUDIT_MYSQL_OK "$logs/native-case-transfer-chain.log"
            grep -Fx HANDOFF_BATCH_WAIT_RECEIPT_AUDIT_MYSQL_OK "$logs/native-case-transfer-chain.log"
            receipt_sql+=" UNION ALL SELECT r.receipt_ref,r.work_ref,r.item_digest,r.request_key,r.cut_version,r.receiver_id,r.received_at,
                c.draft_id,c.revision,f.owner_user_id FROM marketing_handoff_work_receipt r
                JOIN marketing_trade_image_group_final_approval f ON f.decision_id=r.work_ref
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=f.confirmation_id
                WHERE r.item_kind='CASE_WAIT' AND r.receipt_ref IS NOT NULL ORDER BY 2"
            expected=2
        fi
        before="$(sale_mysql_root bk_marketing -e "$receipt_sql")"
        [[ -n "$before" && "$(printf '%s\n' "$before" | wc -l)" == "$expected" ]]
        restart_sale_mysql > "$logs/case-wait-cold-restart.log"
        [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$before" ]]
        printf '%s\n' HANDOFF_CASE_WAIT_RECEIPT_MYSQL_COLD_OK
        if [[ "$expected" == 2 ]]; then printf '%s\n' HANDOFF_GROUP_WAIT_RECEIPT_MYSQL_COLD_OK; fi
    fi
    exit 0
fi
if [[ "${BK_HANDOFF_CASE_AUTHORITY_ONLY:-0}" == 1 ]]; then
    TEST_CASE=beforeSendCaseAuthorityDistinguishesHistoricalTransferFromCurrentRights test_case "$@" \
        > "$logs/native-case-authority.log" 2>&1
    grep -Fx HANDOFF_BEFORE_SEND_CASE_AUTHORITY_MYSQL_OK "$logs/native-case-authority.log"
    exit 0
fi
if [[ "${BK_HANDOFF_BEFORE_SEND_ONLY:-0}" == 1 ]]; then
    TEST_CASE=beforeSendDiagnosticsKeepListingSingleAndGroupSeparateFromActualAttempts test_case "$@" \
        > "$logs/native-before-send.log" 2>&1
    grep -Fx HANDOFF_BEFORE_SEND_THREE_MODES_MYSQL_OK "$logs/native-before-send.log"
    exit 0
fi
if [[ "${BK_HANDOFF_OPEN_TRADE_RECEIPT_ONLY:-0}" == 1 ]]; then
    TEST_CASE=sameReceiverSignsOnlyCurrentOriginalScopeUnsubmittedAndReturnedTradeDrafts test_case "$@" \
        > "$logs/native-open-trade-receipt.log" 2>&1
    grep -Fx HANDOFF_OPEN_TRADE_ORIGINAL_SCOPE_RECEIPTS_MYSQL_OK "$logs/native-open-trade-receipt.log"
    preserved_sql="SELECT r.receipt_ref,r.work_ref,r.request_key,r.item_digest,r.receiver_id,d.actor_user_id,
        d.current_revision,o.company_id,o.department_id,HEX(o.content_digest),x.outcome,x.decision_id
        FROM marketing_handoff_work_receipt r
        JOIN marketing_trade_draft d ON d.draft_id=r.work_ref
        JOIN marketing_trade_draft_original_scope o ON o.draft_id=d.draft_id AND o.revision=1
            AND o.actor_user_id=d.actor_user_id
        LEFT JOIN marketing_trade_draft_review v ON v.draft_id=d.draft_id AND v.revision=1
            AND v.actor_user_id=d.actor_user_id
        LEFT JOIN marketing_trade_draft_decision x ON x.review_id=v.review_id
        WHERE r.receipt_ref IS NOT NULL AND r.item_kind='TRADE_DRAFT' ORDER BY r.work_ref"
    before="$(sale_mysql_root bk_marketing -e "$preserved_sql")"
    [[ -n "$before" && "$(printf '%s\n' "$before" | wc -l)" == 2 ]]
    restart_sale_mysql
    [[ "$(sale_mysql_root bk_marketing -e "$preserved_sql")" == "$before" ]]
    printf '%s\n' HANDOFF_OPEN_TRADE_ORIGINAL_SCOPE_RECEIPTS_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_HANDOFF_QUEUE_LOSS_RECEIPT_ONLY:-0}" == 1 ]]; then
    BK_HANDOFF_RECEIPT_AUDIT_COLD_ONLY=1 \
        TEST_CASE=sameBrokerPersistsPrivateDraftAndOriginalSiteLossReceiptsWithoutClosingOrMovingDeadline test_case "$@" \
        > "$logs/native-legacy-receipts.log" 2>&1
    grep -Fx HANDOFF_RECEIPT_AUDIT_MYSQL_INITIAL_OK "$logs/native-legacy-receipts.log"
    BK_HANDOFF_LISTING_COMPAT_FIXTURE_ONLY=1 \
        TEST_CASE=listingAttemptReceiptsRequireCurrentOriginalAttemptAndNeverGrantSend test_case "$@" \
        > "$logs/native-legacy-listing.log" 2>&1
    grep -Fx HANDOFF_LISTING_MQ_ATTEMPT_RECEIPTS_MYSQL_OK "$logs/native-legacy-listing.log"
    TEST_CASE=signedCaseReceiptBindsSingleAndOrderedGroupWithoutSendingOrReusingAnotherMode test_case "$@" \
        > "$logs/native-legacy-cases.log" 2>&1
    grep -Fx HANDOFF_CASE_MQ_SINGLE_AND_GROUP_RECEIPTS_MYSQL_OK "$logs/native-legacy-cases.log"
    old_sql="SELECT 'PRIVATE_IMAGE',image_ref,receiver_id,cut_version,item_digest,receipt_ref,received_at,revoked_at
        FROM marketing_handoff_private_receipt WHERE receipt_ref IS NOT NULL UNION ALL
        SELECT item_kind,work_ref,receiver_id,cut_version,item_digest,receipt_ref,received_at,revoked_at
        FROM marketing_handoff_work_receipt WHERE item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ','CASE_MQ')
          AND receipt_ref IS NOT NULL ORDER BY 1,2,4"
    prior="$(sale_mysql_root bk_marketing -e "$old_sql")"
    [[ -n "$prior" && "$(printf '%s\n' "$prior" | wc -l)" == 7 ]]
    env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio" \
        BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root" \
        MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade \
        > "$logs/mysql-upgrade.log" 2>&1
    grep -Fx 'Verified marketing-handoff-queue-loss-receipt-20261212-v1' "$logs/mysql-upgrade.log"
    [[ "$(sale_mysql_root bk_marketing -e "$old_sql")" == "$prior" ]]
    TEST_CASE=confirmedQueueLossAllowsOnlyTheSameImageEpisodeAcrossListingAndBothCaseModes test_case "$@" \
        > "$logs/native-loss-receipts.log" 2>&1
    grep -Fx HANDOFF_QUEUE_IMAGE_LOSS_EXACT_RECEIPTS_MYSQL_OK "$logs/native-loss-receipts.log"
    loss_sql="SELECT w.receipt_ref,w.work_ref,w.receiver_id,w.cut_version,w.item_digest,w.revoked_at,
      a.attempt_id,a.receipt_id,a.actor_user_id,a.status,a.content_id,a.content_revision,a.recorded_at,a.lease_expires_at
      FROM marketing_handoff_work_receipt w
      JOIN marketing_publication_delivery_attempt a
        ON BINARY a.attempt_id=BINARY SUBSTRING_INDEX(w.work_ref,':',1)
      WHERE w.item_kind='QUEUE_LOSS' AND w.receipt_ref IS NOT NULL ORDER BY w.work_ref"
    rights_sql="SELECT right_id,revoked_at FROM marketing_publication_right WHERE revoked_at IS NOT NULL ORDER BY right_id"
    group_rights_sql="SELECT right_id,expires_epoch,revoked_epoch FROM marketing_trade_image_group_right ORDER BY right_id"
    loss="$(sale_mysql_root bk_marketing -e "$loss_sql")"
    rights="$(sale_mysql_root bk_marketing -e "$rights_sql")"
    group_rights="$(sale_mysql_root bk_marketing -e "$group_rights_sql")"
    [[ -n "$loss" && "$(printf '%s\n' "$loss" | wc -l)" == 3 && -n "$rights" && -n "$group_rights" ]]
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root bk_marketing -e "$old_sql")" == "$prior" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$loss_sql")" == "$loss" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$rights_sql")" == "$rights" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$group_rights_sql")" == "$group_rights" ]]
    echo HANDOFF_QUEUE_IMAGE_LOSS_AND_LEGACY_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_HANDOFF_CASE_MQ_ATTEMPT_RECEIPT_ONLY:-0}" == 1 ]]; then
    BK_HANDOFF_RECEIPT_AUDIT_COLD_ONLY=1 \
        TEST_CASE=sameBrokerPersistsPrivateDraftAndOriginalSiteLossReceiptsWithoutClosingOrMovingDeadline test_case "$@" \
        > "$logs/native-legacy-receipts.log" 2>&1
    grep -Fx HANDOFF_RECEIPT_AUDIT_MYSQL_INITIAL_OK "$logs/native-legacy-receipts.log"
    BK_HANDOFF_LISTING_COMPAT_FIXTURE_ONLY=1 \
        TEST_CASE=listingAttemptReceiptsRequireCurrentOriginalAttemptAndNeverGrantSend test_case "$@" \
        > "$logs/native-legacy-listing.log" 2>&1
    grep -Fx HANDOFF_LISTING_MQ_ATTEMPT_RECEIPTS_MYSQL_OK "$logs/native-legacy-listing.log"
    old_receipt_sql="SELECT 'PRIVATE_IMAGE',image_ref,receiver_id,cut_version,item_digest,receipt_ref,received_at,revoked_at
        FROM marketing_handoff_private_receipt WHERE receipt_ref IS NOT NULL UNION ALL
        SELECT item_kind,work_ref,receiver_id,cut_version,item_digest,receipt_ref,received_at,revoked_at
        FROM marketing_handoff_work_receipt WHERE item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ') AND receipt_ref IS NOT NULL
        ORDER BY 1,2,4"
    prior_receipts="$(sale_mysql_root bk_marketing -e "$old_receipt_sql")"
    [[ -n "$prior_receipts" && "$(printf '%s\n' "$prior_receipts" | wc -l)" == 5 ]]
    env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio" \
        BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root" \
        MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade \
        > "$logs/mysql-upgrade.log" 2>&1
    grep -Fx 'Verified marketing-handoff-case-mq-receipt-20261212-v1' "$logs/mysql-upgrade.log"
    [[ "$(sale_mysql_root bk_marketing -e "$old_receipt_sql")" == "$prior_receipts" ]]
    TEST_CASE=signedCaseReceiptBindsSingleAndOrderedGroupWithoutSendingOrReusingAnotherMode test_case "$@" \
        > "$logs/native-case-attempt-receipts.log" 2>&1
    grep -Fx HANDOFF_CASE_MQ_SINGLE_AND_GROUP_RECEIPTS_MYSQL_OK "$logs/native-case-attempt-receipts.log"
    case_sql="SELECT w.receipt_ref,w.request_key,w.receiver_id,w.cut_version,w.item_digest,w.revoked_at,
       a.attempt_id,a.receipt_id,a.actor_user_id,a.status,a.attempt_version,a.plan_id,a.plan_version,a.snapshot_hash,
       a.content_id,a.content_revision,a.content_hash,a.lease_expires_at,a.recorded_at
       FROM marketing_handoff_work_receipt w JOIN marketing_publication_delivery_attempt a ON a.attempt_id=w.work_ref
       WHERE w.item_kind='CASE_MQ' AND w.receipt_ref IS NOT NULL ORDER BY w.request_key"
    cases="$(sale_mysql_root bk_marketing -e "$case_sql")"
    [[ -n "$cases" && "$(printf '%s\n' "$cases" | wc -l)" == 2 ]]
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root bk_marketing -e "$old_receipt_sql")" == "$prior_receipts" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$case_sql")" == "$cases" ]]
    echo HANDOFF_CASE_MQ_WITH_LEGACY_RECEIPTS_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_HANDOFF_LISTING_MQ_ATTEMPT_RECEIPT_ONLY:-0}" == 1 ]]; then
    BK_HANDOFF_RECEIPT_AUDIT_COLD_ONLY=1 \
        TEST_CASE=sameBrokerPersistsPrivateDraftAndOriginalSiteLossReceiptsWithoutClosingOrMovingDeadline test_case "$@" \
        > "$logs/native-before-upgrade.log" 2>&1
    grep -Fx HANDOFF_RECEIPT_AUDIT_MYSQL_INITIAL_OK "$logs/native-before-upgrade.log"
    old_receipt_sql="SELECT 'PRIVATE_IMAGE',image_ref,receiver_id,cut_version,item_digest,receipt_ref,received_at
      FROM marketing_handoff_private_receipt WHERE receipt_ref IS NOT NULL UNION ALL
      SELECT item_kind,work_ref,receiver_id,cut_version,item_digest,receipt_ref,received_at
      FROM marketing_handoff_work_receipt WHERE item_kind IN ('TRADE_DRAFT','SITE_LOSS') AND receipt_ref IS NOT NULL
      ORDER BY 1,2"
    prior_receipts="$(sale_mysql_root bk_marketing -e "$old_receipt_sql")"
    [[ -n "$prior_receipts" && "$(printf '%s\n' "$prior_receipts" | wc -l)" == 3 ]]
    env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio" \
        BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root" \
        MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade \
        > "$logs/mysql-upgrade.log" 2>&1
    for step in receipt lookup; do
        grep -Fx "Verified marketing-handoff-listing-mq-$step-20261212-v1" "$logs/mysql-upgrade.log"
    done
    [[ "$(sale_mysql_root bk_marketing -e "$old_receipt_sql")" == "$prior_receipts" ]]
    BK_HANDOFF_RECEIPT_AUDIT_COLD_ONLY=1 \
        TEST_CASE=nativeReceiptAuditColdReadsCurrentAuthoritiesAndOriginalManagedReceipts test_case "$@" \
        > "$logs/native-after-upgrade.log" 2>&1
    grep -Fx HANDOFF_RECEIPT_AUDIT_MYSQL_COLD_OK "$logs/native-after-upgrade.log"
    TEST_CASE=listingAttemptReceiptsRequireCurrentOriginalAttemptAndNeverGrantSend test_case "$@" \
        > "$logs/native-listing-attempt-receipts.log" 2>&1
    grep -Fx HANDOFF_LISTING_MQ_ATTEMPT_RECEIPTS_MYSQL_OK "$logs/native-listing-attempt-receipts.log"
    receipt_sql="SELECT w.receipt_ref,w.request_key,w.receiver_id,w.cut_version,w.item_digest,w.revoked_at,
       a.attempt_id,a.receipt_id,a.actor_user_id,a.status,a.attempt_version,a.plan_id,a.plan_version,a.content_id,
       a.content_revision,a.lease_expires_at,a.recorded_at
       FROM marketing_handoff_work_receipt w JOIN marketing_publication_delivery_attempt a ON a.attempt_id=w.work_ref
       WHERE w.item_kind='LISTING_MQ' AND w.receipt_ref IS NOT NULL ORDER BY w.request_key"
    listing_receipts="$(sale_mysql_root bk_marketing -e "$receipt_sql")"
    [[ -n "$listing_receipts" && "$(printf '%s\n' "$listing_receipts" | wc -l)" == 2 ]]
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root bk_marketing -e "$old_receipt_sql")" == "$prior_receipts" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$listing_receipts" ]]
    echo HANDOFF_LISTING_MQ_ATTEMPT_AND_LEGACY_RECEIPTS_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_HANDOFF_SIGNED_TRADE_ENTRY_ONLY:-0}" == 1 ]]; then
    [[ -n "${HANDOFF_AUTH_TEST_CLASSPATH:-}" ]] || exit 64
    TEST_CASE=authenticatedDirectoryAndCurrentReceiverSignSamePendingTradeItem test_case "$@" \
        > "$logs/native-signed-trade-entry.log" 2>&1
    grep -Fx HANDOFF_SIGNED_TRADE_DIRECTORY_RECEIPT_OK "$logs/native-signed-trade-entry.log"
    if [[ "${BK_HANDOFF_SIGNED_TRADE_LOOPBACK_RPC:-0}" == 1 ]]; then
        grep -Fx HANDOFF_TRADE_IDENTITY_NATIVE_LOOPBACK_OK "$logs/native-signed-trade-entry.log"
    fi
    receipt_sql="SELECT r.receipt_ref,r.request_key,r.receiver_id,r.cut_version,r.item_digest,r.received_at,
       d.actor_user_id,d.current_revision,v.review_id,v.revision
       FROM marketing_handoff_work_receipt r
       JOIN marketing_trade_draft d ON d.draft_id=r.work_ref
       JOIN marketing_trade_draft_review v ON v.draft_id=d.draft_id AND v.actor_user_id=d.actor_user_id
       WHERE r.item_kind='TRADE_DRAFT' AND r.receipt_ref IS NOT NULL AND r.receiver_id=2 AND d.actor_user_id=1
         AND d.current_revision=2 AND v.revision=1"
    before="$(sale_mysql_root bk_marketing -e "$receipt_sql")"
    [[ -n "$before" && "$(printf '%s\n' "$before" | wc -l)" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_work_receipt')" == 1 ]]
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$before" ]]
    echo HANDOFF_SIGNED_TRADE_DIRECTORY_RECEIPT_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_TRADE_ONLY:-0}" == 1 ]]; then
    TEST_CASE=draftCutIsOneItemPerHeadAndNeverTreatsOldReceiptAsCurrent test_case "$@" > "$logs/native-trade-work.log" 2>&1
    grep -Fx HANDOFF_TRADE_WORK_MYSQL_PROJECTION_OK "$logs/native-trade-work.log"
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_QUEUE_ONLY:-0}" == 1 ]]; then
    TEST_CASE=nativeQueueCutRetainsOccupiedKeyAndExpiryDoesNotWriteBack test_case "$@" > "$logs/native-queue-work.log" 2>&1
    grep -Fx HANDOFF_QUEUE_WORK_MYSQL_PROJECTION_OK "$logs/native-queue-work.log"
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_OPEN_WORK_ONLY:-0}" == 1 ]]; then
    TEST_CASE=openWorkCutUsesOneSnapshotAndDoesNotHideNewerEvidence test_case "$@" > "$logs/native-open-work.log" 2>&1
    grep -Fx HANDOFF_OPEN_WORK_MYSQL_CONSISTENT_SNAPSHOT_OK "$logs/native-open-work.log"
    grep -Fx HANDOFF_MATERIAL_OPEN_WORK_MYSQL_SAME_VERSION_OK "$logs/native-open-work.log"
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_MATERIAL_BOUND_ONLY:-0}" == 1 ]]; then
    TEST_CASE=openWorkCutDoesNotTruncateMaterialsAtTheInventoryLimit test_case "$@" > "$logs/native-material-bound.log" 2>&1
    grep -Fx HANDOFF_MATERIAL_OPEN_WORK_MYSQL_LIMIT_OK "$logs/native-material-bound.log"
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_SITE_LOSS_ONLY:-0}" == 1 ]]; then
    TEST_CASE=siteLossCutPreservesOriginalReceiptsAndDeadlinesWithoutClosingOrRenewing test_case "$@" > "$logs/native-site-loss.log" 2>&1
    grep -Fx HANDOFF_SITE_LOSS_MYSQL_DEADLINE_AND_COVERAGE_OK "$logs/native-site-loss.log"
    grep -Fx HANDOFF_FIRST_UNRECORDED_SITE_LOSS_MYSQL_BLOCKED "$logs/native-site-loss.log"
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_LISTING_QUEUE_LOSS_ONLY:-0}" == 1 ]]; then
    TEST_CASE=listingQueueLossKeepsOriginalImagePositionAndReadVersionWithoutExternalDisposition test_case "$@" > "$logs/native-listing-queue-loss.log" 2>&1
    grep -Fx HANDOFF_LISTING_QUEUE_LOSS_MYSQL_ORIGINAL_POSITION_OK "$logs/native-listing-queue-loss.log"
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_THREE_RECEIPTS_ONLY:-0}" == 1 || "${BK_HANDOFF_RECEIPT_AUDIT_COLD_ONLY:-0}" == 1 ]]; then
    TEST_CASE=sameBrokerPersistsPrivateDraftAndOriginalSiteLossReceiptsWithoutClosingOrMovingDeadline test_case "$@" \
        > "$logs/native-three-receipts.log" 2>&1
    if [[ "${BK_HANDOFF_RECEIPT_AUDIT_COLD_ONLY:-0}" == 1 ]]; then
        grep -Fx HANDOFF_RECEIPT_AUDIT_MYSQL_INITIAL_OK "$logs/native-three-receipts.log"
    else
        grep -Fx HANDOFF_THREE_KINDS_REAL_LEDGER_OK "$logs/native-three-receipts.log"
    fi
    # 冷读三类原回执及原失权时间，不从当前状态重建，也不写已恢复的处置。
    receipt_sql="SELECT 'PRIVATE_IMAGE',image_ref,receiver_id,cut_version,item_digest,receipt_ref,received_at
      FROM marketing_handoff_private_receipt WHERE receipt_ref IS NOT NULL UNION ALL
      SELECT item_kind,work_ref,receiver_id,cut_version,item_digest,receipt_ref,received_at
      FROM marketing_handoff_work_receipt WHERE receipt_ref IS NOT NULL ORDER BY 1,2"
    loss_sql="SELECT loss_id,loss_instant,deadline,status FROM marketing_publication_right_loss ORDER BY loss_id"
    receipts="$(sale_mysql_root bk_marketing -e "$receipt_sql")"
    losses="$(sale_mysql_root bk_marketing -e "$loss_sql")"
    [[ "$(printf '%s\n' "$receipts" | wc -l)" == 3 && -n "$losses" ]]
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$receipts" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$loss_sql")" == "$losses" ]]
    if [[ "${BK_HANDOFF_RECEIPT_AUDIT_COLD_ONLY:-0}" == 1 ]]; then
        TEST_CASE=nativeReceiptAuditColdReadsCurrentAuthoritiesAndOriginalManagedReceipts test_case "$@" \
            > "$logs/native-receipt-audit-readback.log" 2>&1
        grep -Fx HANDOFF_RECEIPT_AUDIT_MYSQL_COLD_OK "$logs/native-receipt-audit-readback.log"
        [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$receipts" ]]
        [[ "$(sale_mysql_root bk_marketing -e "$loss_sql")" == "$losses" ]]
    fi
    echo HANDOFF_THREE_RECEIPTS_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_PRIVATE_KINDS_ONLY:-0}" == 1 ]]; then
    TEST_CASE=threeUnusedPrivateKindsUseOneSignedReceiptFlowWithoutImageRights test_case "$@" \
        > "$logs/native-private-kinds.log" 2>&1
    grep -Fx HANDOFF_UNUSED_PRIVATE_KINDS_MYSQL_LEDGER_OK "$logs/native-private-kinds.log"
    receipt_sql="SELECT image_ref,receiver_id,cut_version,item_digest,request_key,receipt_ref,revoked_at
      FROM marketing_handoff_private_receipt WHERE receipt_ref IS NOT NULL ORDER BY image_ref"
    source_sql="SELECT kind,uuid,actor,hash,extra FROM (
      SELECT 'ORIGINAL' kind,s.image_uuid uuid,b.owner_user_id actor,s.image_hash hash,
             CONCAT(COALESCE(e.image_revision,1),':',COALESCE(e.image_hash,s.image_hash)) extra
      FROM marketing_draft_image_success s JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
      LEFT JOIN marketing_draft_image_edit e ON e.image_uuid=s.image_uuid
      LEFT JOIN marketing_draft_image_publication p ON p.image_uuid=s.image_uuid
      WHERE p.image_uuid IS NULL
      UNION ALL
      SELECT 'DERIVATIVE',d.image_uuid,d.creator_id,d.content_hash,CONCAT(d.source_uuid,':',d.source_revision,':',d.direct_grant_id)
      FROM marketing_root_derivative_draft d LEFT JOIN marketing_root_derivative_publication p ON p.image_uuid=d.image_uuid
      WHERE p.image_uuid IS NULL
      UNION ALL
      SELECT 'EXTERNAL_UPLOAD',i.image_uuid,i.owner_user_id,i.content_hash,'1'
      FROM marketing_private_image_import i
      ) materials WHERE actor=41 ORDER BY kind,uuid"
    receipts="$(sale_mysql_root bk_marketing -e "$receipt_sql")"
    sources="$(sale_mysql_root bk_marketing -e "$source_sql")"
    [[ -n "$receipts" && "$(printf '%s\n' "$receipts" | wc -l)" == 3 ]]
    [[ -n "$sources" && "$(printf '%s\n' "$sources" | wc -l)" == 3 ]]
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$receipts" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$source_sql")" == "$sources" ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_draft_image_share')" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt')" == 0 ]]
    echo HANDOFF_UNUSED_PRIVATE_KINDS_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_PRIVATE_RECEIPT_ONLY:-0}" == 1 ]]; then
    TEST_CASE=signedPrivateReceiptUsesExplicitPermitNeverImageAccessAndSurvivesReplay test_case "$@" \
        > "$logs/native-private-receipt.log" 2>&1
    grep -Fx HANDOFF_PRIVATE_RECEIPT_REAL_LEDGER_OK "$logs/native-private-receipt.log"
    # 冷启核对受管原回执和私图归属，不重写、不尝试恢复已撤回权限。
    receipt_sql="SELECT permit_ref,assignment_ref,department_id,cut_version,assignment_version,duty_version,receiver_id,
        image_ref,item_digest,request_key,receipt_ref,received_at,revoked_at
        FROM marketing_handoff_private_receipt WHERE receipt_ref IS NOT NULL ORDER BY permit_ref"
    source_sql="SELECT image_uuid,owner_user_id,content_hash FROM marketing_private_image_import ORDER BY image_uuid"
    receipt="$(sale_mysql_root bk_marketing -e "$receipt_sql")"
    sources="$(sale_mysql_root bk_marketing -e "$source_sql")"
    [[ -n "$receipt" && "$(printf '%s\n' "$receipt" | wc -l)" == 1 && -n "$sources" ]]
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$receipt" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$source_sql")" == "$sources" ]]
    echo HANDOFF_PRIVATE_RECEIPT_MYSQL_COLD_OK
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_MINIMAL_REHEARSAL_ONLY:-0}" == 1 ]]; then
    # 临时签收表只在隔离验收建立，不列入生产迁移。
    sale_mysql_root bk_marketing <<'SQL'
CREATE TABLE bk_handoff_fixture_acceptance (receipt CHAR(36) PRIMARY KEY, item_ref VARCHAR(240) UNIQUE,
    item_version CHAR(64), receiver BIGINT, accepted_at TIMESTAMP(6), assignment_ref CHAR(36),
    assignment_version BIGINT, inventory_ref VARCHAR(80), inventory_version BIGINT);
SQL
    TEST_CASE=minimalSignedHandoffUsesRealArchiveAndRealDeadlinesButPartialCoverageBlocksClosure test_case "$@"         > "$logs/native-minimal-rehearsal.log" 2>&1
    grep -Fx HANDOFF_CURRENT_OPERATIONS_DO_NOT_GRANT_ACCEPTANCE "$logs/native-minimal-rehearsal.log"
    grep -Fx HANDOFF_MINIMAL_MYSQL_REHEARSAL_ONLY_OK "$logs/native-minimal-rehearsal.log"
    # 冷重启后核对三份原签收与实际站内期限，不用现行清单重新生成。
    receipts_sql="SELECT receipt,item_ref,item_version,receiver,accepted_at,assignment_ref,assignment_version,
        inventory_ref,inventory_version FROM bk_handoff_fixture_acceptance ORDER BY item_ref"
    loss_sql="SELECT loss_id,loss_instant,deadline,status FROM marketing_publication_right_loss ORDER BY loss_id"
    receipts="$(sale_mysql_root bk_marketing -e "$receipts_sql")"
    losses="$(sale_mysql_root bk_marketing -e "$loss_sql")"
    [[ "$(printf '%s\n' "$receipts" | wc -l)" == 3 && -n "$losses" ]]
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    [[ "$(sale_mysql_root bk_marketing -e "$receipts_sql")" == "$receipts" ]]
    [[ "$(sale_mysql_root bk_marketing -e "$loss_sql")" == "$losses" ]]
    echo HANDOFF_MINIMAL_MYSQL_COLD_RECEIPTS_AND_DEADLINE_OK
    exit 0
fi
if [[ "${BK_HANDOFF_CUT_JOINT_ARCHIVE_ONLY:-0}" == 1 ]]; then
    TEST_CASE=jointArchiveFreezesPartialEvidenceAndRejectsLateOrRevokedUse test_case "$@" > "$logs/native-joint-capture.log" 2>&1
    grep -Fx HANDOFF_JOINT_ARCHIVE_MYSQL_CAPTURE_OK "$logs/native-joint-capture.log"
    restart_sale_mysql > "$logs/restart.log"
    cat "$logs/restart.log"
    TEST_CASE=nativeJointArchiveColdReadDoesNotRebuildHistoricalEvidence test_case "$@" > "$logs/native-joint-readback.log" 2>&1
    grep -Fx HANDOFF_JOINT_ARCHIVE_MYSQL_COLD_READBACK_OK "$logs/native-joint-readback.log"
    exit 0
fi
TEST_CASE=frozenSourcesIncludeUnusedPrivateImagesAndNewUploadInvalidatesOnlyTheComparison test_case "$@" > "$logs/native-capture.log" 2>&1
grep -Fx HANDOFF_MATERIAL_CUT_NATIVE_GENERIC_OK "$logs/native-capture.log"
restart_sale_mysql > "$logs/restart.log"
cat "$logs/restart.log"
TEST_CASE=nativeProcessRestartReadsBothCutsWithoutRebuildingOrUsingLivePages test_case "$@" > "$logs/native-readback.log" 2>&1
grep -Fx HANDOFF_MATERIAL_CUT_MYSQL_COLD_READBACK_OK "$logs/native-readback.log"
