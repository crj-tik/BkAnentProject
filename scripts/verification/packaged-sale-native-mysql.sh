#!/usr/bin/env bash
# 首版主链可按范围使用原生 MySQL，只启动本轮新建回环实例。
start_sale_mysql() {
    mysql_base="$(realpath "${BK_CUTOVER_MYSQL_BASEDIR:?请提供已验签的 MySQL 目录}")"
    mysql_aio="$(realpath "${BK_CUTOVER_LIBAIO_DIR:?请提供已验签的 libaio 目录}")"
    [[ -r "$mysql_aio/libaio.so.1" ]]
    mkdir -p "$w/mysql-home" "$w/mysql-data" "$w/mysql-bin"
    mysql_env=(env -i PATH=/usr/bin:/bin HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio")
    mysql_port="$(python3 - <<'PY'
import socket
with socket.socket() as sock:
    sock.bind(("127.0.0.1", 0))
    print(sock.getsockname()[1])
PY
)"
    "${mysql_env[@]}" "$mysql_base/bin/mysqld" --no-defaults --version | grep -F 'Ver 8.4.11'
    "${mysql_env[@]}" "$mysql_base/bin/mysqld" --no-defaults --initialize-insecure --basedir="$mysql_base" \
        --datadir="$w/mysql-data" --innodb-use-native-aio=OFF --log-error="$logs/mysql-init.log"
    mysql_root_pw="$(openssl rand -hex 32)"
    marketing_pw="$(openssl rand -hex 32)"
    marketing_read_pw="$(openssl rand -hex 32)"
    cat > "$w/mysql-bootstrap.sql" <<SQL
ALTER USER 'root'@'localhost' IDENTIFIED BY '$mysql_root_pw';
CREATE USER 'root'@'127.0.0.1' IDENTIFIED BY '$mysql_root_pw';
GRANT ALL PRIVILEGES ON *.* TO 'root'@'127.0.0.1' WITH GRANT OPTION;
SQL
    start_sale_mysql_daemon initial "--init-file=$w/mysql-bootstrap.sql"
    rm -- "$w/mysql-bootstrap.sql"
    cat > "$w/mysql-bin/mysql" <<'SH'
#!/bin/bash
set -euo pipefail
exec "$BK_LOCAL_MYSQL_BIN" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$BK_LOCAL_MYSQL_PORT" "$@"
SH
    chmod u+x "$w/mysql-bin/mysql"
    # 先走真实受管清单（包含约束及触发器），不从 H2 改写 DDL。
    local init_root="$root"
    if [[ "${BK_CUSTOMER_ROLE110_MIGRATION_ONLY:-0}" == 1 ]]; then
        init_root="$w/customer-role110-original-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3220 ]]
        awk -F '\t' '$1!=3210&&$1!=3220' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${BK_CUSTOMER_ROLE19_MIGRATION_ONLY:-0}" == 1 ]]; then
        init_root="$w/customer-role19-original-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3200 ]]
        awk -F '\t' '$1!=3190&&$1!=3200' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${BK_CUSTOMER_ROLE18_MIGRATION_ONLY:-0}" == 1 ]]; then
        init_root="$w/customer-role18-original-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3180 ]]
        awk -F '\t' '$1!=3170&&$1!=3180' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${BK_CUSTOMER_ROLE17_MIGRATION_ONLY:-0}" == 1 ]]; then
        # 真正旧306受管清单，先保留旧不明挂牌/original customer账源，再应用3150/3160。
        init_root="$w/customer-role17-original-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3160 ]]
        awk -F '\t' '$1!=3150&&$1!=3160' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${BK_CUSTOMER_ROLE16_MIGRATION_ONLY:-0}" == 1 ]]; then
        # 原305清单到新306，仅受管只读角色集合，不改旧人、原源或证件。
        init_root="$w/customer-role16-original-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3140 ]]
        awk -F '\t' '$1!=3140' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${BK_CUSTOMER_PERSON15_MIGRATION_ONLY:-0}" == 1 ]]; then
        # 真正旧304受管清单，先独立旧行再迁移；没有历史身份原证件时不猜。
        init_root="$w/customer-person15-original-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3130 ]]
        awk -F '\t' '$1!=3130' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${BK_CUSTOMER_MOBILE14_MIGRATION_ONLY:-0}" == 1 ]]; then
        # 仅独占旧 303 清单；本次升级不从原用户、角色、客户号码推测经纪手机。
        init_root="$w/customer-mobile14-original-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3120 ]]
        awk -F '\t' '$1!=3120' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${BK_INTERVIEW_ADMIN_TICKET_MIGRATION_ONLY:-0}" == 1 ]]; then
        # 独占旧301清单，不启动任何旧应用；当前策略不允许旧弱凭据行为回退。
        [[ "$mode" == --interview-browser-auth ]]
        init_root="$w/interview-admin-ticket-original-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3110 ]]
        awk -F '\t' '$1!=3100 && $1!=3110' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${BK_CUSTOMER_ROLE11_MIGRATION_ONLY:-0}" == 1 ]]; then
        # 独占旧300清单，先校验历史输入，再新增3090。本轮不伪造已签历史。
        init_root="$w/customer-role11-original-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3090 ]]
        awk -F '\t' '$1!=3090' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${BK_UVPC116_NATIVE:-0}" == 1 ]]; then
        # 完整 fresh300 单独验证；主链先由真实旧299制品写入本次原业务，再迁移。
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3080 ]]
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {n++} END{print n}' "$root/docker/mysql/init-manifest.tsv")" == 300 ]]
        if [[ "${BK_UVPC116_FRESH_ONLY:-0}" != 1 ]]; then
            init_root="$w/uvpc116-original-manifest"
            mkdir -p "$init_root/docker/mysql"
            ln -s "$root/sql" "$init_root/sql"
            ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
            awk -F '\t' '$1!=3080' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
        fi
    elif [[ "${mode:-}" == --studio-interview-turns && "${BK_STUDIO52_INTERVIEW_NATIVE:-0}" == 1 ]]; then
        # 本轮访谈历史迁移验收排除3050；已独立登记的3060及3070仅涉及 Agent 审计列，保持其受管执行。
        init_root="$w/interview52-baseline-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1==3050 && $3=="interview-turn-receipt-history-20261224-v1" {n++} END{print n+0}' "$root/docker/mysql/init-manifest.tsv")" == 1 ]]
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3080 ]]
        awk -F '\t' '$1!=3050' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${mode:-}" == --interview-agent-privacy && "${BK_UVPC84_INTERVIEW_AGENT_NATIVE:-0}" == 1 && "${BK_UVPC114_NATIVE:-0}" == 1 ]]; then
        # 本轮只验真实旧298项到3070；已登记3060保持原SHA/顺序。
        init_root="$w/uvpc114-baseline-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1==3070 && $3=="agent-event-audit-async-task-capacity-20261224-v1" {n++} END{print n+0}' "$root/docker/mysql/init-manifest.tsv")" == 1 ]]
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3080 ]]
        awk -F '\t' '$1!=3070 && $1!=3080' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    elif [[ "${mode:-}" == --interview-agent-privacy && "${BK_UVPC84_INTERVIEW_AGENT_NATIVE:-0}" == 1 ]]; then
        # 先用真实旧297项清单，随后用同一自有库验证3060及后续3070受管升级和重跑。
        init_root="$w/uvpc84-baseline-manifest"
        mkdir -p "$init_root/docker/mysql"
        ln -s "$root/sql" "$init_root/sql"
        ln -s "$root/docker/mysql/checks" "$init_root/docker/mysql/checks"
        [[ "$(awk -F '\t' '$1==3060 && $3=="agent-event-audit-identifier-capacity-20261224-v1" {n++} END{print n+0}' "$root/docker/mysql/init-manifest.tsv")" == 1 ]]
        [[ "$(awk -F '\t' '$1 ~ /^[0-9]+$/ {last=$1} END{print last}' "$root/docker/mysql/init-manifest.tsv")" == 3080 ]]
        awk -F '\t' '$1!=3060 && $1!=3070 && $1!=3080' "$root/docker/mysql/init-manifest.tsv" > "$init_root/docker/mysql/init-manifest.tsv"
    fi
    env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio" \
        BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$init_root" \
        MYSQL_ROOT_PASSWORD="$mysql_root_pw" PLATFORM_OPERATIONS_DB_PASSWORD="$(openssl rand -hex 32)" \
        PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD="$(openssl rand -hex 32)" \
        bash "$root/scripts/deploy/run-init-manifest.sh" --mode fresh > "$logs/mysql-migrations.log" 2>&1
    diff -u <(awk -F '\t' '$1 ~ /^[0-9]+$/ {print $3}' "$init_root/docker/mysql/init-manifest.tsv" | LC_ALL=C sort) \
      <(sed -nE 's/^Verified (retired migration |previously applied )?([a-z0-9-]+)$/\2/p' "$logs/mysql-migrations.log" | LC_ALL=C sort)
    echo "PACKAGED_SALE_MYSQL_MANIFEST_OK $(awk -F '\t' '$1 ~ /^[0-9]+$/ {n++} END{print n}' "$init_root/docker/mysql/init-manifest.tsv")"
    if [[ "${BK_CUSTOMER_ROLE11_NATIVE:-0}" == 1 && "${BK_CUSTOMER_ROLE11_MIGRATION_ONLY:-0}" == 0 ]]; then
        [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-single-profile-role.sql")" == 1 ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile_role')" == 0 ]]
        echo CUSTOMER_ROLE11_NATIVE_FRESH_301_CURRENT_ROLE_EMPTY_OK
    fi
    if [[ "${BK_INTERVIEW_ADMIN_TICKET_MIGRATION_ONLY:-0}" == 1 ]]; then
        source "$p/packaged-interview-admin-ticket-migration.sh"
        interview_admin_ticket_migration
    elif [[ "${BK_CUSTOMER_ROLE11_MIGRATION_ONLY:-0}" == 1 ]]; then
        source "$p/packaged-customer-role11-native.sh"
        customer_role11_upgrade
    elif [[ "${BK_UVPC116_NATIVE:-0}" == 1 ]]; then
        if [[ "${BK_UVPC116_FRESH_ONLY:-0}" != 1 ]]; then
            [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_tool_invocation' AND COLUMN_NAME='authorization_stop_json'")" == 0 ]]
            echo UVPC116_REAL_ORIGINAL_299_MANIFEST_BEFORE_APPLICATIONS_OK
        fi
    elif [[ "${mode:-}" == --interview-agent-privacy && "${BK_UVPC84_INTERVIEW_AGENT_NATIVE:-0}" == 1 && "${BK_UVPC114_NATIVE:-0}" == 1 ]]; then
        # 真实旧298结构及旧索引；这里只放入合成旧审计用于迁移保留验证，不冒充真实A2A。
        [[ "$(sale_mysql_root bk_agent < "$root/docker/mysql/checks/agent-event-audit-identifier-capacity.sql")" == 1 ]]
        [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit' AND COLUMN_NAME='async_task_id' AND DATA_TYPE='varchar' AND CHARACTER_MAXIMUM_LENGTH=64 AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL")" == 1 ]]
        [[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_event_audit')" == 0 ]]
        [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM bk_schema_migration WHERE migration_id='agent-event-audit-async-task-capacity-20261224-v1'")" == 0 ]]
        sale_mysql_root bk_agent <<'SQL'
INSERT INTO agent_event_audit(event_id,session_id,task_id,agent_id,event_type,content,metadata_json,artifact_id,async_task_id,event_timestamp)
VALUES ('uvpc114-old-audit','uvpc114-migration-fixture',REPEAT('a',64),'interview-agent','a2a.async.completed','合成旧审计','{}',REPEAT('b',64),REPEAT('c',64),1798060800000);
SQL
        local old_audit before_columns before_indexes original_ledger prior_ledger
        local old_sql="SELECT SHA2(CONCAT_WS('|',id,event_id,session_id,task_id,agent_id,event_type,content,metadata_json,artifact_id,async_task_id,event_timestamp,created_at,updated_at,deleted,archived),256) FROM agent_event_audit WHERE event_id='uvpc114-old-audit'"
        local column_sql="SELECT COLUMN_NAME,CHARACTER_SET_NAME,COLLATION_NAME,IS_NULLABLE,COALESCE(COLUMN_DEFAULT,'NULL'),EXTRA,COLUMN_COMMENT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit' AND COLUMN_NAME IN ('task_id','artifact_id','async_task_id') ORDER BY COLUMN_NAME"
        local index_sql="SELECT INDEX_NAME,SEQ_IN_INDEX,COLUMN_NAME,NON_UNIQUE,COALESCE(SUB_PART,0) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit' ORDER BY INDEX_NAME,SEQ_IN_INDEX"
        local prior_sql="SELECT CONCAT(file_sha256,':',check_sha256,':',applied_at) FROM bk_schema_migration WHERE migration_id='agent-event-audit-identifier-capacity-20261224-v1'"
        local ledger_sql="SELECT CONCAT(file_sha256,':',check_sha256,':',applied_at) FROM bk_schema_migration WHERE migration_id='agent-event-audit-async-task-capacity-20261224-v1'"
        old_audit="$(sale_mysql_root bk_agent -e "$old_sql")"
        before_columns="$(sale_mysql_root bk_agent -e "$column_sql")"
        before_indexes="$(sale_mysql_root bk_agent -e "$index_sql")"
        prior_ledger="$(sale_mysql_root bk_agent -e "$prior_sql")"
        [[ "$old_audit" =~ ^[0-9a-f]{64}$ && -n "$before_columns" && -n "$before_indexes" && -n "$prior_ledger" ]]
        local -a managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
            BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
            MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
        "${managed[@]}" > "$logs/uvpc114-3070-upgrade.log" 2>&1
        grep -Fx 'Verified agent-event-audit-async-task-capacity-20261224-v1' "$logs/uvpc114-3070-upgrade.log" >/dev/null
        [[ "$(sale_mysql_root bk_agent < "$root/docker/mysql/checks/agent-event-audit-async-task-capacity.sql")" == 1 ]]
        [[ "$(sale_mysql_root bk_agent -e "$old_sql")" == "$old_audit" && "$(sale_mysql_root bk_agent -e "$prior_sql")" == "$prior_ledger" ]]
        original_ledger="$(sale_mysql_root bk_agent -e "$ledger_sql")"
        [[ -n "$original_ledger" ]]
        "${managed[@]}" > "$logs/uvpc114-3070-repeat.log" 2>&1
        grep -Fx 'Verified previously applied agent-event-audit-async-task-capacity-20261224-v1' "$logs/uvpc114-3070-repeat.log" >/dev/null
        [[ "$(sale_mysql_root bk_agent -e "$old_sql")" == "$old_audit" && "$(sale_mysql_root bk_agent -e "$column_sql")" == "$before_columns" && "$(sale_mysql_root bk_agent -e "$index_sql")" == "$before_indexes" ]]
        [[ "$(sale_mysql_root bk_agent -e "$prior_sql")" == "$prior_ledger" && "$(sale_mysql_root bk_agent -e "$ledger_sql")" == "$original_ledger" ]]
        [[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_event_audit')" == 1 ]]
        [[ "$(sale_mysql_root bk_agent < "$root/docker/mysql/checks/agent-event-audit-identifier-capacity.sql")" == 1 ]]
        [[ "$(sale_mysql_root bk_agent < "$root/docker/mysql/checks/agent-event-audit-async-task-capacity.sql")" == 1 ]]
        echo UVPC114_NATIVE_MANAGED_3070_OLD_AUDIT_INDEXES_3060_LEDGER_REPEAT_OK
    elif [[ "${mode:-}" == --interview-agent-privacy && "${BK_UVPC84_INTERVIEW_AGENT_NATIVE:-0}" == 1 ]]; then
        # 本轮独占库旧列形状真实验证；合成历史仅用于迁移保留测试，不冒称原服务历史。
        [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit' AND COLUMN_NAME IN ('task_id','artifact_id') AND CHARACTER_MAXIMUM_LENGTH=64 AND IS_NULLABLE='YES'")" == 2 ]]
        [[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_event_audit')" == 0 ]]
        sale_mysql_root bk_agent <<'SQL'
INSERT INTO agent_event_audit(event_id,session_id,task_id,agent_id,event_type,content,metadata_json,artifact_id,event_timestamp)
VALUES ('uvpc84-old-audit','uvpc84-migration-fixture',REPEAT('a',64),'interview-agent','agent.completed','合成旧审计','{}',REPEAT('b',64),1798060800000);
SQL
        local old_audit before_columns before_indexes original_ledger
        local old_sql="SELECT SHA2(CONCAT_WS('|',id,event_id,session_id,task_id,agent_id,event_type,content,metadata_json,artifact_id,event_timestamp,created_at,updated_at,deleted,archived),256) FROM agent_event_audit WHERE event_id='uvpc84-old-audit'"
        local column_sql="SELECT COLUMN_NAME,CHARACTER_SET_NAME,COLLATION_NAME,IS_NULLABLE,COALESCE(COLUMN_DEFAULT,'NULL'),EXTRA,COLUMN_COMMENT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit' AND COLUMN_NAME IN ('task_id','artifact_id') ORDER BY COLUMN_NAME"
        local index_sql="SELECT INDEX_NAME,SEQ_IN_INDEX,COLUMN_NAME,NON_UNIQUE,COALESCE(SUB_PART,0) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_event_audit' ORDER BY INDEX_NAME,SEQ_IN_INDEX"
        old_audit="$(sale_mysql_root bk_agent -e "$old_sql")"
        before_columns="$(sale_mysql_root bk_agent -e "$column_sql")"
        before_indexes="$(sale_mysql_root bk_agent -e "$index_sql")"
        [[ "$old_audit" =~ ^[0-9a-f]{64}$ && -n "$before_columns" && -n "$before_indexes" ]]
        local -a managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
            BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
            MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
        "${managed[@]}" > "$logs/uvpc84-3060-upgrade.log" 2>&1
        grep -Fx 'Verified agent-event-audit-identifier-capacity-20261224-v1' "$logs/uvpc84-3060-upgrade.log" >/dev/null
        [[ "$(sale_mysql_root bk_agent < "$root/docker/mysql/checks/agent-event-audit-identifier-capacity.sql")" == 1 ]]
        original_ledger="$(sale_mysql_root bk_agent -e "SELECT CONCAT(file_sha256,':',check_sha256,':',applied_at) FROM bk_schema_migration WHERE migration_id='agent-event-audit-identifier-capacity-20261224-v1'")"
        [[ -n "$original_ledger" ]]
        "${managed[@]}" > "$logs/uvpc84-3060-repeat.log" 2>&1
        grep -Fx 'Verified previously applied agent-event-audit-identifier-capacity-20261224-v1' "$logs/uvpc84-3060-repeat.log" >/dev/null
        [[ "$(sale_mysql_root bk_agent -e "$old_sql")" == "$old_audit" ]]
        [[ "$(sale_mysql_root bk_agent -e "$column_sql")" == "$before_columns" ]]
        [[ "$(sale_mysql_root bk_agent -e "$index_sql")" == "$before_indexes" ]]
        [[ "$(sale_mysql_root bk_agent -e "SELECT CONCAT(file_sha256,':',check_sha256,':',applied_at) FROM bk_schema_migration WHERE migration_id='agent-event-audit-identifier-capacity-20261224-v1'")" == "$original_ledger" ]]
        [[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_event_audit')" == 1 ]]
        echo UVPC84_NATIVE_MANAGED_3060_ORIGINAL_LEGACY_AUDIT_AND_INDEXES_REPEAT_OK
    fi
    sale_mysql_root <<SQL
CREATE USER 'bk_sale_app'@'127.0.0.1' IDENTIFIED BY '$marketing_pw';
CREATE USER 'bk_sale_reader'@'127.0.0.1' IDENTIFIED BY '$marketing_read_pw';
GRANT SELECT, INSERT, UPDATE, DELETE ON bk_marketing.* TO 'bk_sale_app'@'127.0.0.1';
GRANT SELECT ON bk_marketing.* TO 'bk_sale_reader'@'127.0.0.1';
SQL
    marketingdb="jdbc:mysql://127.0.0.1:$mysql_port/bk_marketing?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
    printf 'spring:\n  datasource:\n    username: bk_sale_app\n    password: %s\n    driver-class-name: com.mysql.cj.jdbc.Driver\n' "$marketing_pw" > "$w/marketing-db.yaml"
    if "$native_listing"; then
        local listing_pw
        listing_pw="$(openssl rand -hex 32)"
        listing_read_pw="$(openssl rand -hex 32)"
        sale_mysql_root <<SQL
CREATE USER 'bk_sale_listing_app'@'127.0.0.1' IDENTIFIED BY '$listing_pw';
CREATE USER 'bk_sale_listing_reader'@'127.0.0.1' IDENTIFIED BY '$listing_read_pw';
GRANT SELECT, INSERT, UPDATE, DELETE ON bk_listing.* TO 'bk_sale_listing_app'@'127.0.0.1';
GRANT SELECT ON bk_listing.* TO 'bk_sale_listing_reader'@'127.0.0.1';
SQL
        # 房源事实须由 API 产生，不允许以预置房源或跨库账号代替。
        [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_listing.listing_info')" == 0 ]]
        listingdb="jdbc:mysql://127.0.0.1:$mysql_port/bk_listing?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
        printf 'spring:\n  datasource:\n    username: bk_sale_listing_app\n    password: %s\n    driver-class-name: com.mysql.cj.jdbc.Driver\n' "$listing_pw" > "$w/listing-db.yaml"
    fi
    if "$native_customer"; then
        local customer_pw
        customer_pw="$(openssl rand -hex 32)"
        customer_read_pw="$(openssl rand -hex 32)"
        sale_mysql_root <<SQL
CREATE USER 'bk_sale_customer_app'@'127.0.0.1' IDENTIFIED BY '$customer_pw';
CREATE USER 'bk_sale_customer_reader'@'127.0.0.1' IDENTIFIED BY '$customer_read_pw';
GRANT SELECT, INSERT, UPDATE, DELETE ON bk_customer.* TO 'bk_sale_customer_app'@'127.0.0.1';
GRANT SELECT ON bk_customer.* TO 'bk_sale_customer_reader'@'127.0.0.1';
SQL
        # 仅准备档案；核验与档案修订必须走真实签名入口及受管触发器。
        if [[ "${BK_CUSTOMER_ROLE11_MIGRATION_ONLY:-0}" == 1 ]]; then
            [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_customer.customer_profile WHERE deleted=0')" == 0 ]]
            [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_customer.customer_profile WHERE deleted=1')" == 3 ]]
        else
            [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_customer.customer_profile')" == 0 ]]
        fi
        if [[ "${hr_complete_probe:-0}" != 1 && "${ucid45_probe:-0}" != 1 && "${customer_match12_probe:-0}" != 1 ]]; then
            sale_mysql_root bk_customer < "$p/packaged-listing-fixtures/customer-profiles.sql"
        fi
        customerdb="jdbc:mysql://127.0.0.1:$mysql_port/bk_customer?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
        printf 'spring:\n  datasource:\n    username: bk_sale_customer_app\n    password: %s\n    driver-class-name: com.mysql.cj.jdbc.Driver\n' "$customer_pw" > "$w/customer-db.yaml"
    fi
    if "$native_auth"; then
        auth_app_pw="$(openssl rand -hex 32)"
        auth_read_pw="$(openssl rand -hex 32)"
        sale_mysql_root <<SQL
CREATE USER 'bk_sale_auth_app'@'127.0.0.1' IDENTIFIED BY '$auth_app_pw';
CREATE USER 'bk_sale_auth_reader'@'127.0.0.1' IDENTIFIED BY '$auth_read_pw';
GRANT SELECT, INSERT, UPDATE, DELETE ON bk_auth.* TO 'bk_sale_auth_app'@'127.0.0.1';
GRANT SELECT ON bk_auth.* TO 'bk_sale_auth_reader'@'127.0.0.1';
SQL
        db="jdbc:mysql://127.0.0.1:$mysql_port/bk_auth?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
        printf 'spring:\n  datasource:\n    username: bk_sale_auth_app\n    password: %s\n    driver-class-name: com.mysql.cj.jdbc.Driver\n' "$auth_app_pw" > "$w/auth-db.yaml"
    fi
    if "$native_internal"; then
        local service app_pw read_pw
        for service in agent memory; do
            app_pw="$(openssl rand -hex 32)"
            read_pw="$(openssl rand -hex 32)"
            # 两个应用和两个读回账号各自只访问本服务库，不借用营销库账号。
            sale_mysql_root <<SQL
CREATE USER 'bk_sale_${service}_app'@'127.0.0.1' IDENTIFIED BY '$app_pw';
CREATE USER 'bk_sale_${service}_reader'@'127.0.0.1' IDENTIFIED BY '$read_pw';
GRANT SELECT, INSERT, UPDATE, DELETE ON bk_$service.* TO 'bk_sale_${service}_app'@'127.0.0.1';
GRANT SELECT ON bk_$service.* TO 'bk_sale_${service}_reader'@'127.0.0.1';
SQL
            printf -v "${service}_read_pw" '%s' "$read_pw"
            printf -v "${service}db" 'jdbc:mysql://127.0.0.1:%s/bk_%s?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true' \
                "$mysql_port" "$service"
            printf 'spring:\n  datasource:\n    username: bk_sale_%s_app\n    password: %s\n    driver-class-name: com.mysql.cj.jdbc.Driver\n' \
                "$service" "$app_pw" > "$w/$service-db.yaml"
        done
        # 不从测试夹具预建 run、会话或在售稿，均由本次实际调用产生。
        [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_workflow')" == 0 ]]
        [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_memory.session_shared_memory')" == 0 ]]
    fi
}

sale_mysql_root() {
    "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysql" --no-defaults --protocol=TCP \
        --host=127.0.0.1 --port="$mysql_port" -uroot --batch --skip-column-names --default-character-set=utf8mb4 "$@"
}

start_sale_mysql_daemon() {
    local phase="$1" i
    shift
    "${mysql_env[@]}" "$mysql_base/bin/mysqld" --no-defaults --basedir="$mysql_base" --datadir="$w/mysql-data" --socket= \
        --pid-file="$w/sale-mysql.pid" --port="$mysql_port" --bind-address=127.0.0.1 --skip-name-resolve --mysqlx=OFF \
        --local-infile=OFF --innodb-use-native-aio=OFF --innodb-flush-log-at-trx-commit=1 --skip-log-bin \
        --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci --default-time-zone='+00:00' \
        --log-error="$logs/mysql-$phase.log" "$@" > "$logs/mysql-console-$phase.log" 2>&1 & sale_mysql_pid=$!
    for ((i=0; i<60; i++)); do
        kill -0 "$sale_mysql_pid" || return 1
        if [[ -s "$w/sale-mysql.pid" && "$(cat "$w/sale-mysql.pid")" == "$sale_mysql_pid" ]] \
            && [[ "$(sale_mysql_root -e 'SELECT @@port' 2>/dev/null)" == "$mysql_port" ]]; then
            return 0
        fi
        sleep .5
    done
    return 1
}

restart_sale_mysql() {
    "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults --protocol=TCP \
        --host=127.0.0.1 --port="$mysql_port" -uroot shutdown
    wait "$sale_mysql_pid"
    sale_mysql_pid=
    start_sale_mysql_daemon restarted
    echo "PACKAGED_SALE_MYSQL_RESTARTED"
}
