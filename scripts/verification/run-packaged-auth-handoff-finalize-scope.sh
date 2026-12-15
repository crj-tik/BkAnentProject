#!/usr/bin/env bash
# 只在隔离 Auth 原生库验证 2400 空初装、两阶段与冷持久；不启动真实授予入口。
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
p="$root/scripts/verification"
if ps -eo comm= | grep -qx mysqld; then echo '已有 MySQL，不再启动'; exit 5; fi
w="$(mktemp -d /tmp/bk-handoff-scope-native.XXXXXXXX)"
chmod 700 "$w"
logs="${BK_HANDOFF_SCOPE_LOGDIR:-$w/logs}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup() {
    if [[ -n "$sale_mysql_pid" ]]; then
        "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$mysql_port" -uroot shutdown >/dev/null 2>&1 || kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" || true
    fi
}
trap cleanup EXIT
native_listing=false; native_customer=false; native_auth=true; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
[[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_handoff_finalize_scope_grant')" == 0 ]]
[[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_handoff_finalize_scope_request')" == 0 ]]
sale_mysql_root bk_auth <<'SQL'
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code)
VALUES (9041,'synthetic-scope-config','unusable','fixture','UNKNOWN','fixture'),
       (9042,'synthetic-scope-final','unusable','fixture','UNKNOWN','fixture'),
       (9043,'synthetic-scope-review','unusable','fixture','UNKNOWN','fixture');
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id)
VALUES (9050,'TEST_CO_SCOPE','fixture','COMPANY',NULL,NULL),
       (9051,'TEST_DEPT_SCOPE','fixture','DEPARTMENT',9050,NULL),
       (9052,'TEST_STORE_SCOPE','fixture','STORE',9050,90520);
INSERT INTO auth_handoff_finalize_scope_request
 (request_id,request_version,command_key,configure_event_id,configured_by,reviewer_user_id,company_id,department_id,store_org_id,
  store_business_id,store_org_revision,prior_grant_version,request_digest,valid_from,valid_until)
VALUES ('request-fixture',1,'config-cmd','config-audit',9041,9042,9050,9051,9052,90520,1,0,REPEAT('a',64),'2026-12-15 04:00:00','2026-12-15 06:00:00');
SQL
[[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_handoff_finalize_scope_grant')" == 0 ]]
refuse() {
    local pattern="$1"; shift
    if sale_mysql_root bk_auth -e "$*" >"$logs/constraint.log" 2>&1; then echo '非法输入未拒绝'; return 1; fi
    grep -Eq "$pattern" "$logs/constraint.log"
}
refuse '3819' "UPDATE auth_handoff_finalize_scope_request SET reviewed_by=9041,review_event_id='review-audit',review_key='review-cmd',decided_at='2026-12-15 05:00:00' WHERE request_id='request-fixture'"
refuse '3819' "UPDATE auth_handoff_finalize_scope_request SET reviewed_by=9042,review_event_id='review-audit',review_key='review-cmd',decided_at='2026-12-15 05:00:00' WHERE request_id='request-fixture'"
sale_mysql_root bk_auth <<'SQL'
START TRANSACTION;
UPDATE auth_handoff_finalize_scope_request SET reviewed_by=9043,review_event_id='review-audit',
review_key='review-cmd',decided_at='2026-12-15 05:00:00' WHERE request_id='request-fixture';
INSERT INTO auth_handoff_finalize_scope_grant
 (grant_id,grant_version,reviewer_user_id,company_id,department_id,store_org_id,store_business_id,store_org_revision,operation_code,
 configured_by,configure_event_id,valid_from,valid_until,request_id,reviewed_by,review_event_id)
VALUES ('grant-fixture',1,9042,9050,9051,9052,90520,1,'marketing.handoff.finalize',9041,'config-audit',
'2026-12-15 04:00:00','2026-12-15 06:00:00','request-fixture',9043,'review-audit');
COMMIT;
SQL
refuse '3819' "UPDATE auth_handoff_finalize_scope_grant SET operation_code='marketing.handoff.assign' WHERE grant_id='grant-fixture'"
refuse '1452' "UPDATE auth_handoff_finalize_scope_grant SET request_id='not-found' WHERE grant_id='grant-fixture'"
sale_mysql_root bk_auth -e "UPDATE auth_handoff_finalize_scope_grant SET revoked_at='2026-12-15 05:10:00' WHERE grant_id='grant-fixture'"
restart_sale_mysql
[[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT_WS('|',g.grant_version,r.request_version,r.configured_by,r.reviewed_by,g.reviewer_user_id,g.store_org_revision,g.revoked_at IS NOT NULL) FROM auth_handoff_finalize_scope_grant g JOIN auth_handoff_finalize_scope_request r ON r.request_id=g.request_id AND r.review_event_id=g.review_event_id")" == '1|1|9041|9043|9042|1|1' ]]
echo AUTH_HANDOFF_FINALIZE_SCOPE_NATIVE_2400_TWO_PERSON_COLD_OK
