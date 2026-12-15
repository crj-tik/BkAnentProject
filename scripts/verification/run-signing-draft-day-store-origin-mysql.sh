#!/usr/bin/env bash
# 只用新建回环 MySQL 校验 2330 受管迁移和冷读，真实签名 HTTP 由模块测试覆盖。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
umask 077
[[ "${BK_DRAFT_STORE_LOCAL_TCP:-0}" == 1 || "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
w="$(mktemp -d /tmp/bk-signing-draft-origin.XXXXXXXX)"
logs="${BK_DRAFT_STORE_LOG_DIR:-$(mktemp -d /tmp/bk-signing-draft-origin-logs.XXXXXXXX)}"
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
grep -Fx 'Verified listing-signing-draft-day-store-origin-20261215-v1' "$logs/mysql-migrations.log"
check="$root/docker/mysql/checks/listing-signing-draft-day-store-origin.sql"
[[ "$(sale_mysql_root bk_listing < "$check")" == 1 ]]
sale_mysql_root bk_listing <<'SQL'
INSERT INTO listing_info(id,broker_id,owner_user_id,title,address,layout,area,total_price,status,version)
VALUES (83121,41,123,'fixture-draft-listing','fixture-address','fixture-layout',80,100,'ON_SALE',5);
INSERT INTO listing_signing_draft VALUES
    ('00000000-0000-4000-8000-000000083122',83121,5,9,10,123,41,'fixture-old-no-origin',1760000000000);
START TRANSACTION;
INSERT INTO listing_signing_draft VALUES
    ('00000000-0000-4000-8000-000000083123',83121,5,9,10,123,41,'fixture-new-origin',1760000000000);
INSERT INTO listing_signing_draft_day_store_origin VALUES
    ('00000000-0000-4000-8000-000000083123',83121,5,'2026-12-15',100,123,41,
     99,881,1881,2,100,882,1882,5,'fixture-new-origin',REPEAT('a',64),REPEAT('b',64),REPEAT('c',64),1760000000);
COMMIT;
UPDATE listing_info SET version=6 WHERE id=83121;
SQL
sql="INSERT INTO listing_signing_draft_day_store_origin VALUES ('00000000-0000-4000-8000-000000083124',83121,6,'2026-12-15',100,123,41,99,881,1881,2,100,882,1882,5,'fixture-without-draft',REPEAT('a',64),REPEAT('b',64),REPEAT('c',64),1760000000)"
if sale_mysql_root bk_listing -e "$sql" >"$logs/no-draft.log" 2>&1; then exit 65; fi
grep -F 'ERROR 1452' "$logs/no-draft.log"
restart_sale_mysql
[[ "$(sale_mysql_root bk_listing < "$check")" == 1 ]]
[[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_draft_day_store_origin')" == 1 ]]
[[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_registration')" == 0 ]]
[[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_primary_hold')" == 0 ]]
[[ "$(sale_mysql_root bk_listing -e 'SELECT CONCAT_WS(":",o.listing_version,i.version,o.business_date,o.attributed_store_business_id,o.current_store_business_id) FROM listing_signing_draft_day_store_origin o JOIN listing_info i ON i.id=o.listing_id WHERE o.command_id="fixture-new-origin"')" == '5:6:2026-12-15:1881:1882' ]]
echo LISTING_SIGNING_DRAFT_DAY_STORE_ORIGIN_2330_NATIVE_COLD_OK
