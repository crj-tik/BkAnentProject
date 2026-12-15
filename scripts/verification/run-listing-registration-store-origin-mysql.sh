#!/usr/bin/env bash
# 只验证新回环库的受管迁移、约束、回滚和冷读；不连真实组织或业务环境。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
umask 077
[[ "${BK_LISTING_ORIGIN_LOCAL_TCP:-0}" == 1 || "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
# 显式本地 TCP 模式仍使用下方固定 127.0.0.1、随机端口、新目录和本轮专用凭据。
w="$(mktemp -d /tmp/bk-listing-store-origin.XXXXXXXX)"
logs="${BK_LISTING_ORIGIN_LOG_DIR:-$(mktemp -d /tmp/bk-listing-store-origin-logs.XXXXXXXX)}"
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
start_sale_mysql
grep -Fx 'Verified listing-registration-store-origin-20261215-v1' "$logs/mysql-migrations.log"
check="$root/docker/mysql/checks/listing-registration-store-origin.sql"
[[ "$(sale_mysql_root bk_listing < "$check")" == 1 ]]
sale_mysql_root bk_listing <<'SQL'
INSERT INTO listing_info(id,broker_id,owner_user_id,title,address,layout,area,total_price,status)
VALUES (83100,41,123,'fixture-legacy','fixture-address','fixture-layout',80,100,'PENDING_REVIEW');
START TRANSACTION;
INSERT INTO listing_info(id,broker_id,owner_user_id,title,address,layout,area,total_price,status)
VALUES (83101,41,123,'fixture-new','fixture-address','fixture-layout',80,100,'PENDING_REVIEW');
INSERT INTO listing_registration_store_origin VALUES
    (83101,0,100,123,41,800,1800,'fixture-registration',UNHEX(REPEAT('a',64)),REPEAT('b',64),REPEAT('c',64),1760000000);
COMMIT;
START TRANSACTION;
INSERT INTO listing_info(id,broker_id,owner_user_id,title,address,layout,area,total_price,status)
VALUES (83102,41,123,'fixture-rollback','fixture-address','fixture-layout',80,100,'PENDING_REVIEW');
INSERT INTO listing_registration_store_origin VALUES
    (83102,0,100,123,41,801,1801,'fixture-rollback',UNHEX(REPEAT('a',64)),REPEAT('b',64),REPEAT('d',64),1760000000);
ROLLBACK;
UPDATE listing_info SET version=1 WHERE id=83101;
SQL
sql="INSERT INTO listing_registration_store_origin VALUES (83101,0,100,123,41,801,1801,'fixture-rebind',UNHEX(REPEAT('a',64)),REPEAT('b',64),REPEAT('d',64),1760000000)"
if sale_mysql_root bk_listing -e "$sql" >"$logs/duplicate.log" 2>&1; then exit 65; fi
grep -F 'ERROR 1062' "$logs/duplicate.log"
sql="${sql/83101,0/83100,1}"
if sale_mysql_root bk_listing -e "$sql" >"$logs/wrong-version.log" 2>&1; then exit 65; fi
grep -F 'ERROR 3819' "$logs/wrong-version.log"
sql="${sql/83100,1/83103,0}"
if sale_mysql_root bk_listing -e "$sql" >"$logs/no-parent.log" 2>&1; then exit 65; fi
grep -F 'ERROR 1452' "$logs/no-parent.log"
restart_sale_mysql
[[ "$(sale_mysql_root bk_listing < "$check")" == 1 ]]
[[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_registration_store_origin')" == 1 ]]
[[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_info WHERE id=83102')" == 0 ]]
[[ "$(sale_mysql_root bk_listing -e 'SELECT CONCAT_WS(":",o.listing_version,i.version,o.actor_user_id,o.store_org_id,o.store_business_id,o.command_id) FROM listing_registration_store_origin o JOIN listing_info i ON i.id=o.listing_id WHERE i.id=83101')" == '0:1:123:800:1800:fixture-registration' ]]
echo LISTING_REGISTRATION_STORE_ORIGIN_2300_NATIVE_COLD_OK
