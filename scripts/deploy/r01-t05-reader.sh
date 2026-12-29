# 仅由受管执行器在摘要、卷和端口核对后加载。工作台换地址时拒绝自动扩权。
t05_reader_source() {
  (cd "$ROOT" && python -I -B -X utf8 - "${phase:-r01-t05-reader}" <<'PY'
import json, runpy, sys
from pathlib import Path
guard = runpy.run_path("scripts/deploy/r01-nacos-sync.py")
guard["docker_pipe"]()
if sys.argv[1] == "r01-t05-services":
    for name in ("agent", "memory"):
        guard["private"](Path(".secrets/r01-t05-services") / name)
else:
    guard["private"](Path(".secrets/t05-r01-reader-01/reader"))
r = runpy.run_path("scripts/verification/r01-workbench.py")
cid = r["workbench"]()
network, = json.loads(r["docker"]("network", "inspect", r["NETWORK"]))
print(network["Containers"][cid]["IPv4Address"].split("/")[0], end="")
PY
  )
}

apply_t05_reader() {
  local host secret memory ddl verify count result unlock ledger
  host="$(t05_reader_source)"
  [[ "$host" =~ ^172\.24\.0\.([0-9]{1,3})$ ]] && ((10#${BASH_REMATCH[1]} > 1 && 10#${BASH_REMATCH[1]} < 255)) || return 65
  if [ "${phase:-}" = r01-t05-services ]; then
    count="$(printf "SELECT COUNT(*) FROM mysql.user WHERE User IN ('r01_t05_agent','r01_t05_memory');\n" | mysql_sql)"
    unlock="'r01_t05_agent'@'$host','r01_t05_memory'@'$host'"
    ledger=bk_memory
  else
    count="$(printf "SELECT COUNT(*) FROM mysql.user WHERE User='r01_t05_listing_ro';\n" | mysql_sql)"
    unlock="'r01_t05_listing_ro'@'$host'"
    ledger=bk_listing
  fi
  verify="$(<"$ROOT/$check")"
  verify="${verify//\{\{HOST\}\}/$host}"
  if [ -z "${previous:-}" ]; then
    # 已有同名账号或中断遗留的锁定账号必须先审查，不能改密、覆盖或扩大来源。
    [ "$count" = 0 ] || return 65
    ddl="$(<"$ROOT/$file")"
    ddl="${ddl//\{\{HOST\}\}/$host}"
    if [ "${phase:-}" = r01-t05-services ]; then
      secret="$(<"$ROOT/.secrets/r01-t05-services/agent")"
      memory="$(<"$ROOT/.secrets/r01-t05-services/memory")"
      [[ "$secret" =~ ^[a-f0-9]{64}$ && "$memory" =~ ^[a-f0-9]{64}$ && "$secret" != "$memory" ]] || return 65
      ddl="${ddl//\{\{AGENT\}\}/$secret}"
      ddl="${ddl//\{\{MEMORY\}\}/$memory}"
    else
      secret="$(<"$ROOT/.secrets/t05-r01-reader-01/reader")"
      [[ "$secret" =~ ^[a-f0-9]{64}$ ]] || return 65
      ddl="${ddl//\{\{PASSWORD\}\}/$secret}"
    fi
    printf '%s\n' "$ddl" | mysql_sql >/dev/null 2>&1 || {
      printf '%s\n' 'Reader creation failed; inspect locked account before retry' >&2
      return 65
    }
    unset secret memory ddl
    result="$(printf '%s\n' "${verify//\{\{LOCKED\}\}/Y}" | mysql_sql)"
    [ "$result" = 1 ] && [ "$(t05_reader_source)" = "$host" ] || return 65
    printf "ALTER USER %s ACCOUNT UNLOCK;\n" "$unlock" | mysql_sql
  fi
  result="$(printf '%s\n' "${verify//\{\{LOCKED\}\}/N}" | mysql_sql)"
  [ "$result" = 1 ] || return 65
  if [ -z "${previous:-}" ]; then
    printf "INSERT INTO %s.bk_schema_migration(migration_id,file_sha256,check_sha256) VALUES ('%s','%s','%s');\n" "$ledger" "$version" "$checksum" "$check_checksum" | mysql_sql
    printf 'Verified %s apply=1\n' "$version"
  else
    printf 'Verified %s apply=0\n' "$version"
  fi
}
