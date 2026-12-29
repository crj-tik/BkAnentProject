# 仅由受管执行器在摘要、卷和端口核对后加载。工作台换地址时拒绝自动扩权。
t05_reader_source() {
  (cd "$ROOT" && python -I -B -X utf8 - <<'PY'
import json, runpy
from pathlib import Path
guard = runpy.run_path("scripts/deploy/r01-nacos-sync.py")
guard["docker_pipe"]()
guard["private"](Path(".secrets/t05-r01-reader-01/reader"))
r = runpy.run_path("scripts/verification/r01-workbench.py")
cid = r["workbench"]()
network, = json.loads(r["docker"]("network", "inspect", r["NETWORK"]))
print(network["Containers"][cid]["IPv4Address"].split("/")[0], end="")
PY
  )
}

apply_t05_reader() {
  local host secret ddl verify count result
  host="$(t05_reader_source)"
  [[ "$host" =~ ^172\.24\.0\.([0-9]{1,3})$ ]] && ((10#${BASH_REMATCH[1]} > 1 && 10#${BASH_REMATCH[1]} < 255)) || return 65
  count="$(printf "SELECT COUNT(*) FROM mysql.user WHERE User='r01_t05_listing_ro';\n" | mysql_sql)"
  verify="$(<"$ROOT/$check")"
  verify="${verify//\{\{HOST\}\}/$host}"
  if [ -z "${previous:-}" ]; then
    # 已有同名账号或中断遗留的锁定账号必须先审查，不能改密、覆盖或扩大来源。
    [ "$count" = 0 ] || return 65
    secret="$(<"$ROOT/.secrets/t05-r01-reader-01/reader")"
    [[ "$secret" =~ ^[a-f0-9]{64}$ ]] || return 65
    ddl="$(<"$ROOT/$file")"
    ddl="${ddl//\{\{HOST\}\}/$host}"
    printf '%s\n' "${ddl//\{\{PASSWORD\}\}/$secret}" | mysql_sql >/dev/null 2>&1 || {
      printf '%s\n' 'Reader creation failed; inspect locked account before retry' >&2
      return 65
    }
    unset secret
    result="$(printf '%s\n' "${verify//\{\{LOCKED\}\}/Y}" | mysql_sql)"
    [ "$result" = 1 ] && [ "$(t05_reader_source)" = "$host" ] || return 65
    printf "ALTER USER 'r01_t05_listing_ro'@'%s' ACCOUNT UNLOCK;\n" "$host" | mysql_sql
  fi
  result="$(printf '%s\n' "${verify//\{\{LOCKED\}\}/N}" | mysql_sql)"
  [ "$result" = 1 ] || return 65
  if [ -z "${previous:-}" ]; then
    printf "INSERT INTO bk_listing.bk_schema_migration(migration_id,file_sha256,check_sha256) VALUES ('%s','%s','%s');\n" "$version" "$checksum" "$check_checksum" | mysql_sql
    printf 'Verified %s apply=1\n' "$version"
  else
    printf 'Verified %s apply=0\n' "$version"
  fi
}
