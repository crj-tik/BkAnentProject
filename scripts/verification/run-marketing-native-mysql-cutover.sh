#!/bin/bash
# 不依赖 Docker，使用已验签的 MySQL 8.4.11 本机发行包，只操作本次新建的历史测试库。
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
root="$PWD"
[[ $# -eq 0 ]] || exit 64
# 本次数据库最多监听回环；缺少能够核实的隔离网络时不启动。
[[ -r /proc/net/dev ]] &&
    awk 'NR>2 {split($1,a,":"); if(a[1]=="lo") seen=1; else other=1} END {exit !(seen && !other)}' /proc/net/dev ||
    { echo '请在只有回环网卡的隔离 Linux 环境运行。' >&2; exit 64; }
basedir="$(cd "${BK_CUTOVER_MYSQL_BASEDIR:?请指定已验签的 MySQL 发行包解压目录}" && pwd)"
aio="$(cd "${BK_CUTOVER_LIBAIO_DIR:?请指定已验签的本地 libaio.so.1 目录}" && pwd)"
baseline=decd95759fc440807716d710626f7c105e17155a
baseline_jar="$(realpath "${BK_CUTOVER_BASELINE_JAR:?请指定该基线预先构建的 Marketing JAR}")"
candidate_jar="$root/marketing-content-service/target/marketing-content-service-1.0.0-SNAPSHOT.jar"
[[ -f "$baseline_jar" && -f "$candidate_jar" && -f "$aio/libaio.so.1" ]] || exit 64
w="$(mktemp -d /tmp/bk-mysql-cutover.XXXXXXXX)"
logs="${BK_CUTOVER_LOGDIR:-$(mktemp -d /tmp/bk-mysql-report.XXXXXXXX)}"
mkdir -p "$logs" "$w/bin" "$w/legacy" "$w/data" "$w/home"
sha256sum "$baseline_jar" "$candidate_jar" > "$logs/artifacts.sha256"
daemon=
cleanup() {
    s=$?
    trap - EXIT
    if [[ -n "$daemon" ]]; then
        kill -TERM "$daemon" 2>/dev/null || true
        wait "$daemon" 2>/dev/null || true
    fi
    rm -rf -- "$w"
    printf '隔离 MySQL 验收日志：%s\n' "$logs"
    exit "$s"
}
trap cleanup EXIT
git archive "$baseline" docker/mysql sql scripts/deploy/run-init-manifest.sh | tar -x -C "$w/legacy"
port="$(python3 - <<'PY'
import socket
with socket.socket() as sock:
    sock.bind(("127.0.0.1",0))
    print(sock.getsockname()[1])
PY
)"
cat > "$w/bin/mysql" <<'SH'
#!/bin/bash
set -euo pipefail
# 忽略用户配置及默认端口，也不接受环境传入的真实账号或数据库。
exec "$BK_LOCAL_MYSQL_BIN" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$BK_LOCAL_MYSQL_PORT" "$@"
SH
chmod u+x "$w/bin/mysql"
net_env=(env -i PATH=/usr/bin:/bin HOME="$w/home" LD_LIBRARY_PATH="$aio")
mysqlbin="$basedir/bin/mysql"
mysqld="$basedir/bin/mysqld"
"${net_env[@]}" "$mysqld" --no-defaults --version | grep -F 'Ver 8.4.11'
"${net_env[@]}" "$mysqld" --no-defaults --initialize-insecure --basedir="$basedir" --datadir="$w/data" \
    --innodb-use-native-aio=OFF --log-error="$logs/init.log" > "$logs/init-console.log" 2>&1
rootpw="$(openssl rand -hex 32)"
readpw="$(openssl rand -hex 32)"
apppw="$(openssl rand -hex 32)"
sourcepw="$(openssl rand -hex 32)"
mysql() {
    "${net_env[@]}" MYSQL_PWD="$rootpw" "$mysqlbin" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$port" \
        -uroot --batch --skip-column-names --default-character-set=utf8mb4 "$@"
}
start() {
    local phase="$1" i
    local bootstrap=()
    [[ "$phase" != baseline ]] || bootstrap=("--init-file=$w/bootstrap.sql")
    "${net_env[@]}" "$mysqld" --no-defaults --basedir="$basedir" --datadir="$w/data" --socket= \
        --pid-file="$w/mysqld.pid" --port="$port" --bind-address=127.0.0.1 --skip-name-resolve --mysqlx=OFF --local-infile=OFF \
        --innodb-use-native-aio=OFF --innodb-flush-log-at-trx-commit=1 --skip-log-bin \
        --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci \
        "${bootstrap[@]}" --log-error="$logs/server-$phase.log" > "$logs/console-$phase.log" 2>&1 & daemon=$!
    for ((i=0; i<60; i++)); do
        kill -0 "$daemon" || return 1
        if [[ -s "$w/mysqld.pid" && "$(cat "$w/mysqld.pid")" == "$daemon" ]] \
            && [[ "$(mysql -e 'SELECT @@port' 2>/dev/null)" == "$port" ]]; then
            return 0
        fi
        sleep .5
    done
    return 1
}
stop() {
    "${net_env[@]}" MYSQL_PWD="$rootpw" "$basedir/bin/mysqladmin" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$port" -uroot shutdown
    wait "$daemon"
    daemon=
}
manifest() {
    env -i PATH="$w/bin:/usr/bin:/bin" HOME="$w/home" LD_LIBRARY_PATH="$aio" \
        BK_LOCAL_MYSQL_BIN="$mysqlbin" BK_LOCAL_MYSQL_PORT="$port" BK_INIT_ROOT="$1" \
        MYSQL_ROOT_PASSWORD="$rootpw" PLATFORM_OPERATIONS_DB_PASSWORD="$apppw" PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD="$sourcepw" \
        bash "$1/scripts/deploy/run-init-manifest.sh" --mode "$2"
}
manifest_ids() { awk -F '\t' '$1 ~ /^[0-9]+$/ && $2 != "rag-dev" {print $3}' "$1/docker/mysql/init-manifest.tsv" | LC_ALL=C sort; }
verified_ids() { sed -nE 's/^Verified (retired migration |previously applied )?([a-z0-9-]+)$/\2/p' "$1" | LC_ALL=C sort; }
history() {
    mysql <<'SQL'
SELECT d.content_id,d.owner_user_id,d.current_revision,r.content_hash,r.draft_json,r.listing_snapshot_json,r.created_at
  FROM bk_marketing.marketing_workflow_draft d JOIN bk_marketing.marketing_workflow_draft_revision r
    ON r.content_id=d.content_id AND r.revision_no=d.current_revision
  WHERE d.content_id='mwd-12345678-01f1-4a11-b123-000000000009';
SELECT migration_id,file_sha256,check_sha256,applied_at FROM bk_marketing.bk_schema_migration
  WHERE migration_id='marketing-workflow-drafts-20261203-v1';
SQL
}
receipts() {
    mysql <<'SQL'
SELECT a.task_id,a.attempt_id,a.message_id,a.receipt_id,a.platform,a.status,COALESCE(a.external_id,'-'),
       a.attempt_version,a.recorded_at,r.command_hash,SHA2(CAST(r.result_json AS CHAR),256)
FROM bk_marketing.marketing_publication_delivery_attempt a
JOIN bk_marketing.marketing_publication_workflow_receipt r ON r.task_id=a.task_id AND r.message_id=a.message_id
ORDER BY a.task_id;
SQL
}

# TCP 只监听本机，禁用 UNIX Socket 后以本次私密初始化脚本设置临时迁移账号。
cat > "$w/bootstrap.sql" <<SQL
ALTER USER 'root'@'localhost' IDENTIFIED BY '$rootpw';
CREATE USER 'root'@'127.0.0.1' IDENTIFIED BY '$rootpw';
GRANT ALL PRIVILEGES ON *.* TO 'root'@'127.0.0.1' WITH GRANT OPTION;
SQL
start baseline
rm -- "$w/bootstrap.sql"
manifest "$w/legacy" fresh > "$logs/baseline-migrations.log" 2>&1
diff -u <(manifest_ids "$w/legacy") <(verified_ids "$logs/baseline-migrations.log")
echo "MYSQL_BASELINE_MANIFEST_OK $(manifest_ids "$w/legacy" | wc -l)"
mysql <<'SQL'
INSERT INTO bk_marketing.marketing_workflow_draft (content_id,owner_user_id,current_revision)
VALUES ('mwd-12345678-01f1-4a11-b123-000000000009',77,1);
INSERT INTO bk_marketing.marketing_workflow_draft_revision
  (content_id,revision_no,content_hash,draft_json,listing_snapshot_json,created_at)
VALUES ('mwd-12345678-01f1-4a11-b123-000000000009',1,REPEAT('a',64),
  '{"body":"synthetic legacy sample"}','{"listingId":"101","askingPriceYuan":"3200000.01"}','2026-12-03 06:00:00.123456');
SQL
python3 scripts/verification/mysql-case-cutover-fixtures.py baseline | mysql
history > "$logs/history-before.tsv"
receipts > "$logs/receipts-before.tsv"
[[ "$(wc -l < "$logs/history-before.tsv")" -eq 2 && "$(wc -l < "$logs/receipts-before.tsv")" -eq 1 ]]
manifest "$root" upgrade > "$logs/candidate-migrations.log" 2>&1
# 不允许跳过、不允许重放；与固定基线只应增加两个受管版本。
mapfile -t delta < <(comm -13 <(manifest_ids "$w/legacy") <(manifest_ids "$root"))
[[ "${delta[*]}" == 'marketing-handoff-evidence-20261211-v1 marketing-publication-mq-20261211-v1' ]]
diff -u <(printf '%s\n' "${delta[@]}") <(sed -nE 's/^Verified ([a-z0-9-]+)$/\1/p' "$logs/candidate-migrations.log" | LC_ALL=C sort)
diff -u "$logs/history-before.tsv" <(history)
diff -u "$logs/receipts-before.tsv" <(receipts)
echo 'MYSQL_UPGRADE_PRESERVED_LEGACY_OK'
python3 scripts/verification/mysql-case-cutover-fixtures.py upgraded | mysql
receipts > "$logs/receipts-upgraded.tsv"
[[ "$(wc -l < "$logs/receipts-upgraded.tsv")" -eq 3 ]]
grep -Fq $'PUBLICATION_MQ\tENQUEUED\t-\t3' "$logs/receipts-upgraded.tsv"
grep -Fq $'PUBLICATION_MQ\tOUTCOME_UNKNOWN\t-\t3' "$logs/receipts-upgraded.tsv"

mysql > "$logs/readonly-setup.log" 2>&1 <<SQL
CREATE USER 'bk_initcheck_probe'@'127.0.0.1' IDENTIFIED BY '$readpw';
GRANT SELECT, LOCK TABLES ON bk_marketing.* TO 'bk_initcheck_probe'@'127.0.0.1';
SQL
stop
start restarted
manifest "$root" fresh > "$logs/restarted-migrations.log" 2>&1
diff -u <(manifest_ids "$root") <(verified_ids "$logs/restarted-migrations.log")
! grep -Eq '^Verified [a-z0-9-]+$' "$logs/restarted-migrations.log" || exit 1
diff -u "$logs/history-before.tsv" <(history)
diff -u "$logs/receipts-upgraded.tsv" <(receipts)
echo "MYSQL_RESTART_NO_REPLAY_OK $(manifest_ids "$root" | wc -l)"
# 回退用真实仓储的锁定读取，但没有任何写权限，也不启动外发/MQ。
# 禁写由临时账号验证；不以全局开关替代真实仓储使用的锁定读。
if "${net_env[@]}" MYSQL_PWD="$readpw" "$mysqlbin" --no-defaults --protocol=TCP --host=127.0.0.1 \
    --port="$port" -ubk_initcheck_probe \
    -e "UPDATE bk_marketing.marketing_workflow_draft SET content_id=content_id WHERE 1=0;" > "$logs/readonly-check.log" 2>&1; then
    echo '回退账号意外具备写权限，不启动应用。' >&2
    exit 1
fi
grep -Eq '^ERROR 1142 ' "$logs/readonly-check.log"
BK_ROLLBACK_MYSQL_HOST=127.0.0.1 BK_ROLLBACK_MYSQL_LOOPBACK_PORT="$port" BK_ROLLBACK_MYSQL_SECRET="$readpw" \
    "${MAVEN_BIN:-mvn}" -B -ntp -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=PackagedMarketingRollbackTest -DrollbackMqReceiptsProbe=true \
    "-DrollbackLegacyMarketingJar=$baseline_jar" "-DrollbackCurrentMarketingJar=$candidate_jar" test > "$logs/packaged-rollback.log" 2>&1
grep -Fxq 'PACKAGED_MQ_RECEIPTS_ROLLBACK_OK' "$logs/packaged-rollback.log"
diff -u "$logs/history-before.tsv" <(history)
diff -u "$logs/receipts-upgraded.tsv" <(receipts)
echo 'MYSQL_8_4_NATIVE_MARKETING_READONLY_ROLLBACK_OK'
