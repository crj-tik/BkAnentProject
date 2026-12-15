#!/usr/bin/env bash
# 仅新建回环 MySQL，以真实 Auth 管理服务验证经纪身份历史，不连接已交付环境。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"; p="$root/scripts/verification"
umask 077
[[ "${BK_AUTH_STORE_HISTORY_LOCAL_TCP:-0}" == 1 || "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
if ps -eo comm= | grep -qx mysqld; then exit 65; fi
w="$(mktemp -d /tmp/bk-broker-identity.XXXXXXXX)"
logs="${BK_AUTH_BROKER_HISTORY_LOG_DIR:-$(mktemp -d /tmp/bk-broker-identity-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup() {
    if [[ -n "$sale_mysql_pid" ]]; then kill "$sale_mysql_pid" 2>/dev/null || true; wait "$sale_mysql_pid" 2>/dev/null || true; fi
    rm -rf -- "$w"
}
trap cleanup EXIT
native_listing=false; native_customer=false; native_auth=true; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
[[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/auth-broker-identity-history.sql")" == 1 ]]
sale_mysql_root bk_auth <<'SQL'
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES
  (99301,'broker-history-fixture-admin','!fixture-disabled!','合成身份管理人','ADMIN','fixture-broker-history',1),
  (99302,'broker-history-fixture-user','!fixture-disabled!','合成经纪','BROKER','fixture-broker-history',0);
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (99301,'ACTIVE'),(99302,'ACTIVE');
INSERT INTO auth_role(id,role_code,role_name) VALUES (99301,'TEST_BROKER_HISTORY_ADMIN','合成身份管理');
INSERT IGNORE INTO auth_permission(permission_code,domain,operation) VALUES ('auth.business-identity.manage','auth','business-identity.manage');
INSERT INTO auth_role_permission(role_id,permission_code) VALUES (99301,'auth.business-identity.manage');
INSERT INTO auth_user_role(user_id,role_id) VALUES (99301,99301);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
  (99303,'BROKER_HIST_TEST_CO','合成公司','COMPANY',NULL,NULL),
  (99304,'BROKER_HIST_TEST_STORE','合成业务店','STORE',99303,299304);
INSERT INTO auth_org_membership(user_id,org_id,is_primary,status,valid_from) VALUES (99302,99304,1,'ACTIVE','2026-12-01 00:00:00');
INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (99302,'BROKER',199301);
ALTER TABLE auth_broker_identity_history ADD CONSTRAINT fixture_broker_history_failure CHECK (broker_after<>199399);
SQL
jar="$root/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar"
mkdir "$w/auth-jar" "$w/fixture"
(cd "$w/auth-jar"; "${JAVA_HOME:+$JAVA_HOME/bin/}jar" xf "$jar" BOOT-INF/classes BOOT-INF/lib)
cp="$w/auth-jar/BOOT-INF/classes:$w/auth-jar/BOOT-INF/lib/*:$w/fixture"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$cp" -d "$w/fixture" "$p/fixtures/PackagedBrokerIdentityHistory.java"
verify_broker_history() {
    BK_SALE_AUTH_APP_PW="$auth_app_pw" "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$cp" \
        com.bkanent.auth.authorization.PackagedBrokerIdentityHistory "$db" "$1"
}
verify_broker_history warm
restart_sale_mysql
verify_broker_history cold
