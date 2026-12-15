#!/usr/bin/env bash
# 真实历史结果只读切片的原生快照验收；不启动业务服务或渠道。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
p="$root/scripts/verification"
umask 077
if ps -eo comm= | grep -qx mysqld; then echo '已有本地 MySQL，不再启动'; exit 5; fi
w="$(mktemp -d /tmp/bk-handoff-historical-external.XXXXXXXX)"
logs="${BK_HANDOFF_EXTERNAL_LOGDIR:-$(mktemp -d /tmp/bk-handoff-historical-logs.XXXXXXXX)}"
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
CREATE TABLE bk_handoff_material_probe_marker (nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_handoff_material_probe_marker VALUES ('$probe_marker');
SQL
BK_HANDOFF_MATERIAL_TEST_PORT="$mysql_port" BK_HANDOFF_MATERIAL_TEST_SECRET="$probe_password" \
    BK_HANDOFF_MATERIAL_TEST_MARKER="$probe_marker" "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl marketing-content-service -am \
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest='MarketingHandoffMaterialCutTest#externalUnresolvedAndVerifiedAbsentNeverReuseAnOldCaseCut' \
    test >"$logs/probe.log" 2>&1
grep -Fx HANDOFF_HISTORICAL_EXTERNAL_SCOPE_CUT_NO_SEND_OK "$logs/probe.log"
versions="SELECT CONCAT_WS('|',cut_version,item_hash) FROM marketing_handoff_joint_cut ORDER BY cut_version"
before="$(sale_mysql_root bk_marketing -e "$versions")"
[[ "$(printf '%s\n' "$before" | wc -l)" == 2 ]]
restart_sale_mysql
[[ "$(sale_mysql_root bk_marketing -e "$versions")" == "$before" ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_resend')" == 0 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE status="OUTCOME_UNKNOWN"')" == 3 ]]
echo HANDOFF_HISTORICAL_EXTERNAL_SCOPE_MYSQL_COLD_NO_SEND_OK
