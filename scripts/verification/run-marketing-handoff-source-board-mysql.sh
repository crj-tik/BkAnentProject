#!/usr/bin/env bash
# 原生只读来源清单及旧签收冷回读；不启动业务应用或渠道。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
p="$root/scripts/verification"
umask 077
if ps -eo comm= | grep -qx mysqld; then echo '已有本地 MySQL，不启动第二套'; exit 5; fi
w="$(mktemp -d /tmp/bk-source-board.XXXXXXXX)"
logs="${BK_SOURCE_BOARD_LOGDIR:-$(mktemp -d /tmp/bk-source-board-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup() {
    if [[ -n "$sale_mysql_pid" ]]; then
        "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$mysql_port" -uroot shutdown >/dev/null 2>&1 || kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" || true
    fi
    rm -rf -- "$w"
}
trap cleanup EXIT
native_listing=false; native_customer=false; native_auth=false; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
probe_password="$(openssl rand -hex 32)"
probe_marker="$(openssl rand -hex 32)"
sale_mysql_root bk_marketing <<SQL
CREATE USER 'bk_handoff_material_probe'@'127.0.0.1' IDENTIFIED BY '$probe_password';
GRANT SELECT, INSERT, UPDATE ON bk_marketing.* TO 'bk_handoff_material_probe'@'127.0.0.1';
CREATE TABLE bk_handoff_material_probe_marker(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_handoff_material_probe_marker VALUES ('$probe_marker');
SQL
BK_HANDOFF_MATERIAL_TEST_PORT="$mysql_port" BK_HANDOFF_MATERIAL_TEST_SECRET="$probe_password" \
    BK_HANDOFF_MATERIAL_TEST_MARKER="$probe_marker" "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl marketing-content-service -am \
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest='MarketingHandoffMaterialCutTest#sourceBoardFiltersUnsharedPrivateItemsAndRejectsSplitOrDrift' \
    test >"$logs/probe.log" 2>&1
grep -Fx HANDOFF_MATERIAL_BOARD_EMPTY_EXACT_MISSING_SPLIT_DRIFT_OK "$logs/probe.log"
cut="SELECT CONCAT_WS('|',assignment_ref,department_id,cut_version,item_hash)
     FROM marketing_handoff_joint_cut ORDER BY cut_version"
receipts="SELECT CONCAT_WS('|',receipt_ref,assignment_ref,department_id,cut_version,receiver_id,item_digest)
          FROM marketing_handoff_private_receipt WHERE receipt_ref IS NOT NULL ORDER BY receipt_ref"
before_archive="$(sale_mysql_root bk_marketing -e "$cut")"
before_receipts="$(sale_mysql_root bk_marketing -e "$receipts")"
[[ -n "$before_archive" && "$(printf '%s\n' "$before_archive" | wc -l)" == 2 ]]
[[ -n "$before_receipts" && "$(printf '%s\n' "$before_receipts" | wc -l)" == 2 ]]
draft_origins="SELECT CONCAT_WS('|',d.draft_id,d.current_revision,COALESCE(o.company_id,0),COALESCE(o.department_id,0),
                        HEX(v.content_digest),COALESCE(HEX(o.content_digest),'-'))
               FROM marketing_trade_draft d
               JOIN marketing_trade_draft_revision v ON v.draft_id=d.draft_id AND v.revision=d.current_revision
               LEFT JOIN marketing_trade_draft_original_scope o ON o.draft_id=d.draft_id AND o.revision=v.revision
               ORDER BY d.draft_id"
before_drafts="$(sale_mysql_root bk_marketing -e "$draft_origins")"
[[ "$(printf '%s\n' "$before_drafts" | wc -l)" == 3 ]]
[[ "$(printf '%s\n' "$before_drafts" | grep -cF '|1|0|0|')" == 1 ]]
site_loss="SELECT CONCAT_WS('|',l.loss_id,l.attempt_id,l.deadline,l.status,a.receipt_id,w.item_digest,w.receipt_ref)
           FROM marketing_publication_right_loss l
           JOIN marketing_publication_delivery_attempt a ON a.attempt_id=l.attempt_id
           JOIN marketing_handoff_work_receipt w ON w.work_ref=l.loss_id AND w.item_kind='SITE_LOSS'
           WHERE w.receipt_ref IS NOT NULL"
before_site="$(sale_mysql_root bk_marketing -e "$site_loss")"
[[ -n "$before_site" && "$(printf '%s\n' "$before_site" | wc -l)" == 1 && "$before_site" == *"|PENDING|"* ]]
restart_sale_mysql
[[ "$(sale_mysql_root bk_marketing -e "$site_loss")" == "$before_site" ]]
[[ "$(sale_mysql_root bk_marketing -e "$draft_origins")" == "$before_drafts" ]]
[[ "$(sale_mysql_root bk_marketing -e "$cut")" == "$before_archive" ]]
[[ "$(sale_mysql_root bk_marketing -e "$receipts")" == "$before_receipts" ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_work_receipt')" == 1 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_draft_image_share')" == 0 ]]
echo 'HANDOFF_SOURCE_BOARD_NATIVE_EXACT_MISSING_COLD_NO_EFFECT_OK'
