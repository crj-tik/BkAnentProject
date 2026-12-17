#!/usr/bin/env bash
# 仅数据库的隔离验收：无服务制品、无外部消息、无正式业务写入。
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
root="$PWD"
! ps -eo comm= | grep -qx mysqld
w="$(mktemp -d /tmp/bk-handoff-move-case.XXXXXXXX)"
logs="${BK_HANDOFF_MOVE_NATIVE_LOGDIR:-$(mktemp -d /tmp/bk-handoff-move-case-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup() {
    if [[ -n "$sale_mysql_pid" ]]; then
        "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults \
            --protocol=TCP --host=127.0.0.1 --port="$mysql_port" -uroot shutdown >/dev/null 2>&1 || kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" || true
    fi
    rm -rf -- "$w"
}
trap cleanup EXIT
native_listing=false; native_customer=false; native_auth=false; native_internal=false
source "$root/scripts/verification/packaged-sale-native-mysql.sh"
start_sale_mysql
[[ "$(sale_mysql_root bk_marketing < docker/mysql/checks/marketing-handoff-move-case.sql)" == 1 ]]
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_move_case')" == 0 ]]
a=00000000-0000-0032-0000-000000000067
d=00000000-0000-0032-0000-000000000069
e=00000000-0000-4000-8000-000000002750
r=00000000-0000-4000-8000-000000002751
other_event=00000000-0000-4000-8000-000000002752
other_case=00000000-0000-4000-8000-000000002753
sale_mysql_root bk_marketing <<SQL
INSERT INTO marketing_handoff_evidence VALUES
 ('ASSIGNMENT','$a',1,50,103,105,405,101,'native-2750-assignment',CURRENT_TIMESTAMP(6),TIMESTAMPADD(HOUR,2,CURRENT_TIMESTAMP(6)),CURRENT_TIMESTAMP(6),0),
 ('DUTY','$d',1,50,0,105,405,102,'native-2750-duty',CURRENT_TIMESTAMP(6),TIMESTAMPADD(HOUR,2,CURRENT_TIMESTAMP(6)),CURRENT_TIMESTAMP(6),0);
SQL
case_sql() {
    printf "INSERT INTO marketing_handoff_move_case VALUES ('%s','%s',50,103,881,1881,105,'ASSIGNMENT','%s',%s,'%s','%s',%s,101,102,REPEAT('a',64),CURRENT_TIMESTAMP(6))" "$1" "$2" "$a" "$3" "$4" "$d" "$5"
}
refuse() {
    local error="$1"; shift
    if sale_mysql_root bk_marketing -e "$(case_sql "$@")" >"$w/negative.log" 2>&1; then exit 1; fi
    grep -Eq "ERROR ${error} " "$w/negative.log"
}
refuse 1452 "$e" "$r" 2 DUTY 1
refuse 1452 "$e" "$r" 1 DUTY 2
refuse 3819 "$e" "$r" 1 ASSIGNMENT 1
sale_mysql_root bk_marketing -e "$(case_sql "$e" "$r" 1 DUTY 1)"
refuse 1062 "$e" "$other_case" 1 DUTY 1
refuse 1062 "$other_event" "$r" 1 DUTY 1
refuse 1062 "$other_event" "$other_case" 1 DUTY 1
snapshot() {
    sale_mysql_root bk_marketing <<'SQL'
START TRANSACTION READ ONLY;
SELECT * FROM marketing_handoff_move_case ORDER BY auth_event_id;
SELECT * FROM marketing_handoff_evidence ORDER BY evidence_kind,evidence_ref,evidence_version;
SELECT COUNT(*) FROM marketing_handoff_participant_cut;
SELECT COUNT(*) FROM marketing_handoff_work_receipt;
COMMIT;
SQL
}
before="$(snapshot)"
[[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_move_case')" == 1 ]]
printf '%s\n' HANDOFF_MOVE_CASE_2750_NATIVE_FK_AND_UNIQUENESS_OK
restart_sale_mysql
[[ "$(snapshot)" == "$before" ]]
[[ "$(sale_mysql_root bk_marketing < docker/mysql/checks/marketing-handoff-move-case.sql)" == 1 ]]
printf '%s\n' HANDOFF_MOVE_CASE_2750_NATIVE_COLD_STABLE_NO_RECEIPT_OK
