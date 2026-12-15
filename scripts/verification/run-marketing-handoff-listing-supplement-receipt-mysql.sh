#!/usr/bin/env bash
# 原生同一签收人冷回执；不启动业务应用、渠道或外发能力。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
p="$root/scripts/verification"
umask 077
if ps -eo comm= | grep -qx mysqld; then echo '已有本地 MySQL，不启动第二套'; exit 5; fi
w="$(mktemp -d /tmp/bk-listing-supplement-ack.XXXXXXXX)"
logs="${BK_LISTING_SUPPLEMENT_ACK_LOGDIR:-$(mktemp -d /tmp/bk-listing-supplement-ack-logs.XXXXXXXX)}"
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
method=listingPendingSigningReceiptIsTypedFreshAndOwnOnly
ack=HANDOFF_LISTING_PENDING_TYPED_RECEIPT_ONLY_NO_APPROVAL_OK
kind=LISTING_PENDING_SIGNING
expected_request=accepted-one
marker=HANDOFF_LISTING_PENDING_TYPED_NATIVE_2450_COLD_NO_EFFECT_OK
if [[ "${BK_HANDOFF_PENDING_TRANSFER_RECEIPT:-0}" == 1 ]]; then
    method=pendingTransferReceiptRequiresOwnCurrentVersionAndFreshReceiptSource
    ack=HANDOFF_LISTING_PENDING_TRANSFER_RECEIPT_TYPED_FRESH_OWN_ONLY_OK
    kind=LISTING_PENDING_TRANSFER
    expected_request=pending-transfer-accepted-one
    marker=HANDOFF_LISTING_PENDING_TRANSFER_RECEIPT_NATIVE_2560_COLD_NO_APPROVAL_OK
fi
BK_HANDOFF_MATERIAL_TEST_PORT="$mysql_port" BK_HANDOFF_MATERIAL_TEST_SECRET="$probe_password" \
    BK_HANDOFF_MATERIAL_TEST_MARKER="$probe_marker" "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl marketing-content-service -am \
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest="MarketingHandoffMaterialCutTest#$method" \
    test >"$logs/probe.log" 2>&1
grep -Fx "$ack" "$logs/probe.log"
receipt="SELECT CONCAT_WS('|',assignment_ref,department_id,archive_version,assignment_version,duty_version,receiver_id,item_ref,item_version,request_key,receipt_ref,received_at)
FROM marketing_handoff_listing_supplement_receipt"
before="$(sale_mysql_root bk_marketing -e "$receipt")"
[[ "$before" == *"$expected_request|"* ]]
[[ "$(printf '%s\n' "$before" | wc -l)" == 1 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_customer_supplement_receipt')" == 0 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT item_kind FROM marketing_handoff_listing_supplement_receipt')" == "$kind" ]]
if [[ "$kind" == LISTING_PENDING_TRANSFER ]]; then
    # 直接验证 MySQL CHECK 拒绝第七种未知类别，不能仅靠调用端枚举。
    if sale_mysql_root bk_marketing -e "UPDATE marketing_handoff_listing_supplement_receipt SET item_kind='UNRELATED_WORK'" \
            >"$logs/unknown-kind.log" 2>&1; then
        echo '独立未知类别不得入账'; exit 1
    fi
    grep -F 'chk_listing_supplement_kind' "$logs/unknown-kind.log" >/dev/null
fi
archive="$(sale_mysql_root bk_marketing -e 'SELECT item_hash FROM marketing_handoff_joint_cut')"
restart_sale_mysql
[[ "$(sale_mysql_root bk_marketing -e "$receipt")" == "$before" ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT item_hash FROM marketing_handoff_joint_cut')" == "$archive" ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_work_receipt')" == 0 ]]
echo "$marker"
