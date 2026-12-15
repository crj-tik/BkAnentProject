#!/usr/bin/env bash
# 只验证本轮回环 Auth 台账的受管迁移、约束和冷读；不访问现有环境。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
p="$root/scripts/verification"
umask 077
[[ "${BK_AUTH_STORE_HISTORY_LOCAL_TCP:-0}" == 1 || "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
# 显式本地 TCP 模式仍使用下方固定 127.0.0.1、随机端口、新目录和本轮专用凭据。
w="$(mktemp -d /tmp/bk-auth-store-history.XXXXXXXX)"
logs="${BK_AUTH_STORE_HISTORY_LOG_DIR:-$(mktemp -d /tmp/bk-auth-store-history-logs.XXXXXXXX)}"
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
[[ "${BK_AUTH_HISTORICAL_VIEWING_STORE_PROBE:-0}" == 0 ]] || native_auth=true
native_internal=false
source "$root/scripts/verification/packaged-sale-native-mysql.sh"
start_sale_mysql
grep -Fx 'Verified auth-work-store-membership-event-20261215-v1' "$logs/mysql-migrations.log"
check="$root/docker/mysql/checks/auth-work-store-membership-event.sql"
[[ "$(sale_mysql_root bk_auth < "$check")" == 1 ]]
[[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_work_store_membership_event')" == 0 ]]
sale_mysql_root bk_auth <<'SQL'
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
VALUES (99120,'fixture-auth-membership','!fixture-disabled!','合成成员','BROKER','fixture-store',0);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
    (99121,'FIXTURE_ROOT','合成公司','COMPANY',NULL,NULL),(99122,'FIXTURE_SHOP','合成门店','STORE',99121,99123);
INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from)
VALUES (99124,99120,99122,1,'ACTIVE','2026-12-15 01:00:00');
INSERT INTO auth_work_store_membership_event VALUES
    (99124,'OPEN','ADD_EFFECTIVE',99120,99121,99122,99123,1,'2026-12-15 01:00:00',NULL,
     '2026-12-15 01:00:00',99120,'fixture-start-event');
UPDATE auth_org_unit SET store_business_id=99125,revision=2 WHERE id=99122;
START TRANSACTION;
UPDATE auth_org_membership SET status='ENDED',valid_until='2026-12-15 04:00:00' WHERE id=99124;
-- 同一表追加关账必须复用第一条映射，不能重读当前 99125。
INSERT INTO auth_work_store_membership_event
    SELECT membership_id,'CLOSE','MOVE_OUT',user_id,company_id,store_org_id,store_business_id,store_org_revision,
           valid_from,planned_until,'2026-12-15 04:00:00',99120,'fixture-move-event'
    FROM auth_work_store_membership_event WHERE membership_id=99124 AND event_slot='OPEN';
COMMIT;
SQL
sql="INSERT INTO auth_work_store_membership_event VALUES (99124,'CLOSE','CANCEL',99120,99121,99122,99125,2,'2026-12-15 01:00:00',NULL,'2026-12-15 00:00:01',99120,'fixture-duplicate')"
if sale_mysql_root bk_auth -e "$sql" >"$logs/duplicate.log" 2>&1; then exit 65; fi
grep -F 'ERROR 1062' "$logs/duplicate.log"
sql="INSERT INTO auth_work_store_membership_event VALUES (99124,'OTHER','CANCEL',99120,99121,99122,99125,2,'2026-12-15 01:00:00',NULL,'2026-12-15 00:00:01',99120,'fixture-invalid')"
if sale_mysql_root bk_auth -e "$sql" >"$logs/invalid-action.log" 2>&1; then exit 65; fi
grep -F 'ERROR 3819' "$logs/invalid-action.log"
run_historical_store_probe() {
    BK_SALE_AUTH_APP_PW="$auth_app_pw" "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$fixture_cp" \
        com.bkanent.auth.authorization.PackagedHistoricalViewingStoreDirectory "$db" "$1"
}
if [[ "${BK_AUTH_HISTORICAL_VIEWING_STORE_PROBE:-0}" == 1 ]]; then
    auth_jar="$root/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar"
    mkdir -p "$w/auth-jar" "$w/auth-fixture"
    (cd "$w/auth-jar"; "${JAVA_HOME:+$JAVA_HOME/bin/}jar" xf "$auth_jar" BOOT-INF/classes BOOT-INF/lib)
    fixture_cp="$w/auth-jar/BOOT-INF/classes:$w/auth-jar/BOOT-INF/lib/*:$w/auth-fixture"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$fixture_cp" -d "$w/auth-fixture" \
        "$p/fixtures/PackagedHistoricalViewingStoreDirectory.java"
    sale_mysql_root bk_auth <<'SQL'
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES
  (99201,'viewing-origin-test-admin','!fixture-disabled!','合成目录管理人','ADMIN','fixture-viewing',1),
  (99202,'viewing-origin-test-actor','!fixture-disabled!','合成经纪','BROKER','fixture-viewing',0);
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (99201,'ACTIVE'),(99202,'ACTIVE');
INSERT INTO auth_role(id,role_code,role_name) VALUES (99201,'VIEWING_TEST_DIR_ADMIN','隔离验证角色');
INSERT IGNORE INTO auth_permission(permission_code,domain,operation) VALUES ('auth.users.manage','auth','users.manage');
INSERT INTO auth_role_permission(role_id,permission_code) VALUES (99201,'auth.users.manage');
INSERT INTO auth_user_role(user_id,role_id) VALUES (99201,99201);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
  (99203,'HIST_VIEW_TEST_CO','合成公司','COMPANY',NULL,NULL),
  (99204,'HIST_VIEW_TEST_OLD','合成旧店','STORE',99203,199204),
  (99205,'HIST_VIEW_TEST_NEW','合成新店','STORE',99203,199205);
SQL
    run_historical_store_probe warm
fi
restart_sale_mysql
[[ "$(sale_mysql_root bk_auth < "$check")" == 1 ]]
[[ "$(sale_mysql_root bk_auth -e 'SELECT GROUP_CONCAT(CONCAT_WS(":",o.action_code,o.store_business_id,o.store_org_revision,d.store_business_id) ORDER BY o.event_at) FROM auth_work_store_membership_event o JOIN auth_org_unit d ON o.store_org_id=d.id WHERE o.membership_id=99124')" == 'ADD_EFFECTIVE:99123:1:99125,MOVE_OUT:99123:1:99125' ]]
echo AUTH_WORK_STORE_MEMBERSHIP_HISTORY_2310_NATIVE_COLD_OK
if [[ "${BK_AUTH_HISTORICAL_VIEWING_STORE_PROBE:-0}" == 1 ]]; then
    run_historical_store_probe cold
fi
