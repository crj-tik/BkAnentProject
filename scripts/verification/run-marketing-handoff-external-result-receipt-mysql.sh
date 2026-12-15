#!/usr/bin/env bash
# 原生同一签收人冷回执；不启动业务应用、渠道或外发能力。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
p="$root/scripts/verification"
umask 077
if ps -eo comm= | grep -qx mysqld; then echo '已有本地 MySQL，不启动第二套'; exit 5; fi
w="$(mktemp -d /tmp/bk-external-result-ack.XXXXXXXX)"
logs="${BK_EXTERNAL_RESULT_ACK_LOGDIR:-$(mktemp -d /tmp/bk-external-ack-logs.XXXXXXXX)}"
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
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest='MarketingHandoffMaterialCutTest#externalUnknownIsReceivedByTheSameExistingAccountManagerOnlyWithoutRecordingAnOutcome' \
    test >"$logs/probe.log" 2>&1
grep -Fx HANDOFF_EXTERNAL_RESULT_MANAGER_RECEIPT_NO_SEND_MYSQL_OK "$logs/probe.log"
receipt="SELECT CONCAT_WS('|',assignment_ref,department_id,cut_version,assignment_version,duty_version,receiver_id,work_ref,item_digest,request_key,receipt_ref,received_at)
FROM marketing_handoff_work_receipt WHERE item_kind='EXTERNAL_RESULT' AND receipt_ref IS NOT NULL"
before="$(sale_mysql_root bk_marketing -e "$receipt")"
[[ "$before" =~ external-result-receive\| ]]
[[ "$(printf '%s\n' "$before" | wc -l)" == 1 ]]
restart_sale_mysql
[[ "$(sale_mysql_root bk_marketing -e "$receipt")" == "$before" ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_resend')" == 0 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_verification')" == 0 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_correction')" == 0 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE status="OUTCOME_UNKNOWN"')" == 1 ]]
echo 'HANDOFF_EXTERNAL_RESULT_RECEIPT_NATIVE_2430_COLD_NO_SEND_OK'
