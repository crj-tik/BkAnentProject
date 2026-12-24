# 新策略只在本轮独占MySQL验证真实受管迁移；旧行是明确合成的历史结构输入。
interview_admin_ticket_migration(){
    [[ "$mode" == --interview-browser-auth && "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_permission WHERE permission_code='interview.credential.revoke.all'")" == 0 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_interview' AND TABLE_NAME='interview_participant_ticket' AND COLUMN_NAME IN ('revoked_by_user_id','revoked_by_permission_revision','revoked_operation')")" == 0 ]]
    [[ "$(sale_mysql_root bk_interview -e 'SELECT COUNT(*) FROM interview_participant_ticket')" == 0 ]]
    sale_mysql_root bk_interview <<'SQL'
INSERT INTO interview_participant_ticket(id,session_id,user_id,purpose,ticket_hash,expires_at,revoked_at,revision)
VALUES (70111,70121,70131,'READ',SHA2('synthetic-schema-fixture-one',256),DATE_ADD(NOW(),INTERVAL 1 MINUTE),NULL,1),
       (70112,70122,70132,'RESPOND',SHA2('synthetic-schema-fixture-two',256),DATE_SUB(NOW(),INTERVAL 1 DAY),DATE_SUB(NOW(),INTERVAL 2 DAY),2);
SQL
    local tickets="SELECT id,SHA2(CAST(JSON_ARRAY(id,session_id,user_id,purpose,ticket_hash,expires_at,revoked_at,revision,created_at,updated_at,deleted) AS CHAR),256) FROM interview_participant_ticket ORDER BY id"
    local grants="SELECT role_id,permission_code FROM auth_role_permission ORDER BY role_id,permission_code"
    local states="SELECT user_id,permission_revision,credential_epoch,status FROM auth_user_authorization_state ORDER BY user_id"
    local -a managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
       BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
       MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
    sale_mysql_root bk_interview -e "$tickets" > "$w/interview-ticket-old.before"
    sale_mysql_root bk_auth -e "$grants" > "$w/interview-ticket-grants.before"
    sale_mysql_root bk_auth -e "$states" > "$w/interview-ticket-states.before"
    "${managed[@]}" > "$logs/interview-admin-ticket-upgrade.log" 2>&1
    grep -Fx 'Verified interview-credential-revoke-all-auth-20261224-v1' "$logs/interview-admin-ticket-upgrade.log" >/dev/null
    grep -Fx 'Verified interview-ticket-revocation-actor-20261224-v1' "$logs/interview-admin-ticket-upgrade.log" >/dev/null
    [[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/interview-credential-revoke-all-auth.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_interview < "$root/docker/mysql/checks/interview-ticket-revocation-actor.sql")" == 1 ]]
    diff -q "$w/interview-ticket-old.before" <(sale_mysql_root bk_interview -e "$tickets")
    diff -q "$w/interview-ticket-grants.before" <(sale_mysql_root bk_auth -e "$grants")
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code='interview.credential.revoke.all'")" == 0 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE revoked_by_user_id IS NULL AND revoked_by_permission_revision IS NULL AND revoked_operation IS NULL")" == 2 ]]
    sale_mysql_root bk_auth -e "$states" > "$w/interview-ticket-states.after"
    python3 - "$w/interview-ticket-states.before" "$w/interview-ticket-states.after" <<'PY'
from pathlib import Path
import sys
a,b=[[line.split('\t') for line in Path(x).read_text().splitlines()] for x in sys.argv[1:]]
assert a and len(a)==len(b) and all(x[0]==y[0] and int(y[1])==int(x[1])+1 and x[2:]==y[2:] for x,y in zip(a,b))
PY
    local outbox="SELECT event_id,reason,affected_users,revisions FROM auth_authorization_outbox WHERE event_id LIKE 'interview-credential-revoke-all-%' ORDER BY event_id"
    sale_mysql_root bk_auth -e "$outbox" > "$w/interview-ticket-outbox.after"
    [[ "$(wc -l < "$w/interview-ticket-outbox.after")" == "$(wc -l < "$w/interview-ticket-states.after")" ]]
    "${managed[@]}" > "$logs/interview-admin-ticket-repeat.log" 2>&1
    grep -Fx 'Verified previously applied interview-credential-revoke-all-auth-20261224-v1' "$logs/interview-admin-ticket-repeat.log" >/dev/null
    grep -Fx 'Verified previously applied interview-ticket-revocation-actor-20261224-v1' "$logs/interview-admin-ticket-repeat.log" >/dev/null
    diff -q "$w/interview-ticket-old.before" <(sale_mysql_root bk_interview -e "$tickets")
    diff -q "$w/interview-ticket-grants.before" <(sale_mysql_root bk_auth -e "$grants")
    diff -q "$w/interview-ticket-states.after" <(sale_mysql_root bk_auth -e "$states")
    diff -q "$w/interview-ticket-outbox.after" <(sale_mysql_root bk_auth -e "$outbox")
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE revoked_by_user_id IS NULL AND revoked_by_permission_revision IS NULL AND revoked_operation IS NULL")" == 2 ]]
    echo INTERVIEW_ADMIN_TICKET_MANAGED_301_TO_303_REPEAT_NO_DEFAULT_GRANT_UNCHANGED_OLD_TICKETS_UNKNOWN_AUDIT_OK
}
