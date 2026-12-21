# 仅由已完成整份 manifest 哈希、r01 标签与端点校验的入口加载。
apply_r01_agent() (
  # 调用者开启命令跟踪或自动导出变量时也不泄露暂存口令。
  set +x +a
  local previous ledger expected count state uuid result staged driver line pw
  # 不对其它库执行迁移；本域所有前序文件与检查哈希必须已原样入账，未知历史也拒绝。
  ledger="$(printf "SELECT CONCAT(migration_id,':',file_sha256,':',check_sha256) FROM bk_agent.bk_schema_migration WHERE migration_id<>'%s' ORDER BY BINARY migration_id;\n" "$version" | mysql_sql)"
  expected="$(printf '%s\n' "${agent_history[@]}" | LC_ALL=C sort)"
  [ "$ledger" = "$expected" ] || { printf '%s\n' 'Existing bk_agent ledger is missing, unexpected or changed' >&2; return 65; }
  previous="$(printf "SELECT CONCAT(file_sha256,':',check_sha256) FROM bk_agent.bk_schema_migration WHERE migration_id='%s';\n" "$version" | mysql_sql)"
  [ -z "$previous" ] || [ "$previous" = "$checksum:$check_checksum" ] || { printf '%s\n' 'Applied Agent migration checksum changed' >&2; return 65; }
  count="$(printf "SELECT COUNT(*) FROM mysql.user WHERE User='agent_host_jvm';\n" | mysql_sql)"
  state=existing
  if [ "$count" = 0 ] && [ -z "$previous" ]; then
    state=new
  else
    # 已有账号（包括已有记录但账号消失）绝不重置或补权。
    result="$(mysql_sql < "$ROOT/$check")"
    [ "$result" = 1 ] || { printf '%s\n' 'Existing Agent account differs; no changes made' >&2; return 65; }
  fi
  uuid="$(printf 'SELECT @@server_uuid;\n' | mysql_sql)"
  driver="$(cygpath -u "$USERPROFILE")/.m2/repository/com/mysql/mysql-connector-j/8.4.0/mysql-connector-j-8.4.0.jar"
  [ -f "$driver" ] && command -v java >/dev/null || { printf '%s\n' 'Windows JDK and project Connector/J 8.4.0 required' >&2; return 69; }
  staged="$ROOT/.secrets/host-jvm-agent-db/updates.env"
  powershell.exe -NoProfile -NonInteractive -File "$(cygpath -w "$ROOT/scripts/deploy/r01-host-agent-db-stage.ps1")" -Account "$state"
  if [ "$state" = new ]; then
    # 只将经约束的密码填入 CREATE USER；不放入 argv、环境、临时 SQL 或诊断输出。
    local user_line password_line
    { IFS= read -r user_line; IFS= read -r password_line; } < "$staged"
    [[ "$user_line" = DEV_APP_MYSQL_USER=agent_host_jvm && "$password_line" =~ ^DEV_APP_MYSQL_PASSWORD=([0-9a-f]{64})$ ]] || return 65
    pw="${BASH_REMATCH[1]}"
    {
      while IFS= read -r line || [ -n "$line" ]; do
        printf '%s\n' "${line//<staged-agent-password>/\'$pw\'}"
      done < "$ROOT/$file"
    } | mysql_sql >/dev/null
    unset pw password_line BASH_REMATCH
    result="$(mysql_sql < "$ROOT/$check")"
    [ "$result" = 1 ] || { printf '%s\n' 'Agent account postcondition failed; not recorded' >&2; return 65; }
  fi
  # 同名旧账号也必须用原口令从目标 JVM 真实登录；验证失败不写历史。
  java -Dfile.encoding=UTF-8 -cp "$(cygpath -w "$driver")" "$(cygpath -w "$ROOT/scripts/deploy/R01HostAgentJdbc.java")" "$(cygpath -w "$staged")" "$uuid"
  if [ -z "$previous" ]; then
    printf "INSERT INTO bk_agent.bk_schema_migration(migration_id,file_sha256,check_sha256) VALUES ('%s','%s','%s');\n" "$version" "$checksum" "$check_checksum" | mysql_sql >/dev/null
  fi
  printf 'Verified %s (%s account)\n' "$version" "$state"
)
