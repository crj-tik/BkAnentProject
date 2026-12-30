#!/usr/bin/env bash
# The same reviewed, checksummed initialization plan drives fresh MySQL and upgrades.
# Never enumerate sql/migrations/*.sql. Secrets stay in the existing mysql process env.
set -euo pipefail
ROOT="${BK_INIT_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
MANIFEST="$ROOT/docker/mysql/init-manifest.tsv"
MODE=upgrade
CONTAINER=""
DRY_RUN=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --mode) [ "$#" -ge 2 ] || { printf '%s\n' '--mode requires fresh|upgrade|r01-host-agent|r01-t05|r01-t05-reader|r01-t05-services|r01-t05-permission|r01-t05-addresses|r01-t05-qwen' >&2; exit 64; }; MODE="$2"; shift 2 ;;
    --container) [ "$#" -ge 2 ] || { printf '%s\n' '--container requires a name' >&2; exit 64; }; CONTAINER="$2"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    *) printf 'Unknown option: %s\n' "$1" >&2; exit 64 ;;
  esac
done
agent_version=r01-host-agent-runtime-20261221-v1
case "$MODE" in
  fresh|upgrade) ;;
  r01-host-agent|r01-t05|r01-t05-reader|r01-t05-services|r01-t05-permission|r01-t05-addresses|r01-t05-qwen) [ "$CONTAINER" = bk-rag-dev-r01-mysql-1 ] || { printf '%s\n' 'Expected existing r01 MySQL container' >&2; exit 64; } ;;
  *) printf '%s\n' 'Invalid initialization mode' >&2; exit 64 ;;
esac
agent_entries=0
t05_entries=0
reader_entries=0
service_entries=0
permission_entries=""
address_entries=0
qwen_entries=0
binding_entries=0
agent_history=()
[ -f "$MANIFEST" ] || { printf '%s\n' 'Initialization manifest missing' >&2; exit 66; }
command -v sha256sum >/dev/null || { printf '%s\n' 'sha256sum is required' >&2; exit 69; }
rag_dev=0
# 专用开发栈只在新卷首启时建号。密码格式错误必须在执行任何迁移前拒绝。
if [ "$MODE" = fresh ] && [ -z "$CONTAINER" ] && [ -n "${RAG_DEV_MYSQL_PASSWORD:-}" ]; then
  [[ "$RAG_DEV_MYSQL_PASSWORD" =~ ^[A-Fa-f0-9]{48,64}$ ]] || {
    printf '%s\n' 'RAG_DEV_MYSQL_PASSWORD must contain 48 to 64 hex characters' >&2
    exit 64
  }
  rag_dev=1
fi
# Validate the entire manifest BEFORE any DDL. Identifiers are a closed reviewed set.
last=0
while IFS=$'\t' read -r order phase version db file checksum check check_checksum extra; do
  check_checksum="${check_checksum%$'\r'}"
  extra="${extra%$'\r'}"
  case "$order" in ''|\#*) continue ;; esac
  [[ "$order" =~ ^([0-9]{3}|[1-9][0-9]{3})$ && "$version" =~ ^[a-z0-9-]+$ ]] || exit 65
  [ "$((10#$order))" -gt "$last" ] || { printf '%s\n' 'Manifest order must be unique and increasing' >&2; exit 65; }
  last="$((10#$order))"
  case "$phase:$db" in
    r01-t05-qwen:bk_rag)
      [ "$version" = r01-t05-qwen-20261230-v1 ] || exit 65
      qwen_entries=$((qwen_entries+1)) ;;
    r01-t05-addresses:bk_memory)
      [ "$version" = r01-t05-addresses-20261230-v1 ] || exit 65
      address_entries=$((address_entries+1)) ;;
    r01-t05-permission:bk_memory)
      permission_entries+="$version " ;;
    r01-t05-services:bk_memory)
      [ "$version" = r01-t05-services-20261229-v1 ] || exit 65
      service_entries=$((service_entries+1)) ;;
    r01-t05-reader:bk_listing)
      [ "$version" = r01-t05-reader-20261229-v1 ] || exit 65
      reader_entries=$((reader_entries+1)) ;;
    r01-t05:bk_listing)
      [ "$version" = r01-t05-listing-20261228-v1 ] || exit 65
      t05_entries=$((t05_entries+1)) ;;
    r01-host-agent:bk_agent)
      [ "$version" = "$agent_version" ] || exit 65
      agent_entries=$((agent_entries + 1)) ;;
    fresh:bk_auth|fresh:bk_interview|rag-dev:bk_rag|\
    upgrade:bk_auth|upgrade:bk_agent|upgrade:bk_rag|upgrade:bk_listing|upgrade:bk_memory|\
    upgrade:bk_interview|upgrade:bk_marketing|upgrade:bk_notification|upgrade:bk_business|\
    upgrade:bk_contract|upgrade:bk_settlement|upgrade:bk_business_review|upgrade:bk_knowledge|upgrade:bk_platform_operations|\
    upgrade:bk_customer) ;;
    *) exit 65 ;;
  esac
  [[ "$file" =~ ^sql/[a-zA-Z0-9_./-]+\.sql$ && "$check" =~ ^docker/mysql/checks/[a-zA-Z0-9_-]+\.sql$ ]] || exit 65
  [[ "$file" != *..* && "$check" != *..* && "$checksum" =~ ^[a-f0-9]{64}$ && "$check_checksum" =~ ^[a-f0-9]{64}$ && -z "${extra:-}" ]] || exit 65
  # Canonical LF checksums survive Git's Windows/Linux checkout conversion.
  actual="$(tr -d '\r' < "$ROOT/$file" | sha256sum)"; actual="${actual%% *}"
  check_actual="$(tr -d '\r' < "$ROOT/$check" | sha256sum)"; check_actual="${check_actual%% *}"
  [ "$actual" = "$checksum" ] && [ "$check_actual" = "$check_checksum" ] || { printf 'Checksum mismatch: %s\n' "$version" >&2; exit 65; }
  if [ "$phase:$db" = upgrade:bk_agent ]; then agent_history+=("$version:$checksum:$check_checksum"); fi
  if [ "$phase:$db:$version" = upgrade:bk_rag:rag-listing-binding-20261224-v1 ]; then
    binding_entries=$((binding_entries+1))
  fi
done < "$MANIFEST"
if [ "$MODE" = r01-t05-permission ]; then
  [ "$permission_entries" = 'r01-t05-lock-20261229-v1 r01-t05-sample-20261229-v2 r01-t05-region-20261230-v1 ' ] || exit 65
elif [ "$MODE" = r01-t05-services ]; then
  [ "$service_entries" = 1 ] || exit 65
elif [ "$MODE" = r01-t05-reader ]; then
  [ "$reader_entries" = 1 ] || exit 65
fi
if [ "$MODE" = r01-t05 ]; then
  [ "$t05_entries:$binding_entries" = 1:1 ] || exit 65
  if [ "$DRY_RUN" = 0 ]; then
    # 先核定两个独立的生成器输出，不能读取查询、答案、模型或任意数据目录。
    t05_source="${R01_T05_INPUT:?Missing verified T05 directory}/listing/source.json"
    t05_history="$R01_T05_INPUT/evaluation/dev/listings.json"
    [ "$(sha256sum < "$t05_source" | cut -d' ' -f1)" = c22fe38f0fcd7a75428cf33854e504fb45d226f454294ec8f9f0561c24677ebc ] || exit 65
    [ "$(sha256sum < "$t05_history" | cut -d' ' -f1)" = 99a7ffdb81bf9058a9af347bee7ca1b01a97abbd5b5c23ac88a0187b6b1e2c86 ] || exit 65
  fi
fi
if [ "$MODE" = r01-host-agent ]; then
  [ "$agent_entries" = 1 ] && [ "${#agent_history[@]}" -gt 0 ] || { printf '%s\n' 'Agent migration or history missing' >&2; exit 65; }
fi
if [ "$DRY_RUN" -eq 0 ] && [ -n "$CONTAINER" ]; then
  owner="$(docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}}:{{index .Config.Labels "com.docker.compose.service"}}' "$CONTAINER")"
  if [[ "$MODE" = r01-* ]]; then
    # 仅具名开发迁移可接管 r01，不能借此执行普通整库升级。
    [ "$owner" = bk-rag-dev-r01:mysql ] || { printf '%s\n' 'Refusing non-r01 MySQL container' >&2; exit 64; }
    binding="$(docker inspect --format '{{(index .NetworkSettings.Networks "bk-rag-dev-r01_bk").Gateway}}:{{range .Mounts}}{{if eq .Destination "/var/lib/mysql"}}{{.Name}}{{end}}{{end}}:{{json (index .NetworkSettings.Ports "3306/tcp")}}' "$CONTAINER")"
    [ "$binding" = '172.24.0.1:bk-rag-dev-r01_mysql-data:[{"HostIp":"127.0.0.1","HostPort":"3306"}]' ] || { printf '%s\n' 'Unexpected r01 MySQL volume or endpoint' >&2; exit 64; }
  else
    [ "$owner" = bk-anent-dev:mysql ] || { printf '%s\n' 'Refusing non-project MySQL container' >&2; exit 64; }
  fi
fi
if [ "$MODE" = r01-t05-qwen ]; then
  [ "$qwen_entries" = 1 ] || exit 65
  if [ "$DRY_RUN" = 0 ]; then
    cd "$ROOT"
    exec python -I -B -X utf8 scripts/verification/r01_compose.py ledger --managed
  fi
fi
if [ "$MODE" = r01-t05-addresses ]; then
  [ "$address_entries" = 1 ] || exit 65
  if [ "$DRY_RUN" = 0 ]; then
    cd "$ROOT"
    exec python -I -B -X utf8 scripts/verification/r01_compose.py addresses --managed
  fi
fi
# 临时加锁和定向样本必须成对恢复，不能作为一次性结构迁移记入永久账本。
if [ "$MODE" = r01-t05-permission ] && [ "$DRY_RUN" = 0 ]; then
  cd "$ROOT"
  if [ "${R01_T05_ACTION:-}" = pool ] || [ "${R01_T05_ACTION:-}" = recover-pool ]; then
    exec python -I -B -X utf8 scripts/verification/r01_pool.py --managed
  fi
  exec python -I -B -X utf8 scripts/verification/r01_private.py --managed
fi
mysql_sql() {
  if [[ "$MODE" = r01-* ]]; then
    # 此单项不用平台凭据；管理员口令只从已核对容器的环境取，不经宿主转发。
    MSYS_NO_PATHCONV=1 docker exec -i "$CONTAINER" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --no-defaults -uroot --protocol=socket --batch --skip-column-names --default-character-set=utf8mb4'
  elif [ -n "$CONTAINER" ]; then
    MSYS_NO_PATHCONV=1 docker exec -i "$CONTAINER" sh -c '
      app_hex=""
      source_hex=""
      if [ -n "${PLATFORM_OPERATIONS_DB_PASSWORD:-}" ]; then
        app_hex="$(printf "%s" "$PLATFORM_OPERATIONS_DB_PASSWORD" | od -An -tx1 | tr -d " \n")"
      fi
      if [ -n "${PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD:-}" ]; then
        source_hex="$(printf "%s" "$PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD" | od -An -tx1 | tr -d " \n")"
      fi
      {
        if [ -n "$app_hex" ]; then printf "SET @platform_operations_app_password=CONVERT(0x%s USING utf8mb4);\n" "$app_hex"; fi
        if [ -n "$source_hex" ]; then printf "SET @platform_operations_source_password=CONVERT(0x%s USING utf8mb4);\n" "$source_hex"; fi
        cat
      } | MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --batch --skip-column-names --default-character-set=utf8mb4
    '
  else
    app_hex=""
    source_hex=""
    if [ -n "${PLATFORM_OPERATIONS_DB_PASSWORD:-}" ]; then
      app_hex="$(printf "%s" "$PLATFORM_OPERATIONS_DB_PASSWORD" | od -An -tx1 | tr -d ' \n')"
    fi
    if [ -n "${PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD:-}" ]; then
      source_hex="$(printf "%s" "$PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD" | od -An -tx1 | tr -d ' \n')"
    fi
    {
      if [ -n "$app_hex" ]; then printf "SET @platform_operations_app_password=CONVERT(0x%s USING utf8mb4);\n" "$app_hex"; fi
      if [ -n "$source_hex" ]; then printf "SET @platform_operations_source_password=CONVERT(0x%s USING utf8mb4);\n" "$source_hex"; fi
      cat
    } | MYSQL_PWD="${MYSQL_ROOT_PASSWORD:?MYSQL_ROOT_PASSWORD is required}" mysql -uroot --batch --skip-column-names --default-character-set=utf8mb4
  fi
}
retirement_ledger_exists=0
if [ "$DRY_RUN" -eq 0 ] && [[ "$MODE" != r01-* ]]; then
  retirement_ledger_exists="$(printf "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_auth' AND table_name='retired_schema_migration';\n" | mysql_sql)"
fi
while IFS=$'\t' read -r order phase version db file checksum check check_checksum extra; do
  check_checksum="${check_checksum%$'\r'}"
  extra="${extra%$'\r'}"
  case "$order" in ''|\#*) continue ;; esac
  if [ "$MODE" = r01-host-agent ]; then
    [ "$phase" = r01-host-agent ] || continue
    printf '%s %s -> %s [%s]\n' "$order" "$version" "$db" "$phase"
    if [ "$DRY_RUN" = 0 ]; then
      source "$ROOT/scripts/deploy/r01-host-agent-db.sh"
      apply_r01_agent
    fi
    continue
  fi
  [ "$phase" != r01-host-agent ] || continue
  if [ "$MODE" = r01-t05-addresses ] || [ "$MODE" = r01-t05-qwen ]; then
    if [ "$phase" = "$MODE" ]; then printf '%s %s -> %s [%s]\n' "$order" "$version" "$db" "$phase"; fi
    continue
  fi
  [ "$phase" != r01-t05-addresses ] && [ "$phase" != r01-t05-qwen ] || continue
  if [ "$MODE" = r01-t05-permission ]; then
    if [ "$phase" = "$MODE" ]; then printf '%s %s -> %s [%s]\n' "$order" "$version" "$db" "$phase"; fi
    continue
  fi
  [ "$phase" != r01-t05-permission ] || continue
  if [ "$MODE" = r01-t05-reader ] || [ "$MODE" = r01-t05-services ]; then
    [ "$phase" = "$MODE" ] || continue
  elif [ "$phase" = r01-t05-reader ] || [ "$phase" = r01-t05-services ]; then
    continue
  fi
  if [ "$MODE" = r01-t05 ]; then
    case "$phase:$db:$version" in
      upgrade:bk_rag:rag-listing-binding-20261224-v1|r01-t05:bk_listing:r01-t05-listing-20261228-v1) ;;
      *) continue ;;
    esac
  elif [ "$phase" = r01-t05 ]; then
    continue
  fi
  if [ "$MODE" = upgrade ] && [ "$phase" = fresh ]; then continue; fi
  if [ "$phase" = rag-dev ] && [ "$rag_dev" != 1 ]; then continue; fi
  printf '%s %s -> %s [%s]\n' "$order" "$version" "$db" "$phase"
  [ "$DRY_RUN" -eq 0 ] || continue
  # A reviewed retirement preserves exact historical per-schema checksums centrally before dropping a schema.
  # Never silently accept a re-created retired database or an altered historical migration.
  case "$db" in
    bk_contract|bk_settlement|bk_business|bk_business_review|bk_knowledge)
      if [ "$retirement_ledger_exists" = 1 ]; then
        retired="$(printf "SELECT CONCAT(file_sha256, ':', check_sha256, ':', retirement_state) FROM bk_auth.retired_schema_migration WHERE schema_name='%s' AND migration_id='%s';\n" "$db" "$version" | mysql_sql)"
        if [ -n "$retired" ]; then
          case "$retired" in
            "$checksum:$check_checksum:prepared"|"$checksum:$check_checksum:retired") ;;
            *) printf 'Retired migration checksum or state changed: %s\n' "$version" >&2; exit 65 ;;
          esac
          schema_present="$(printf "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='%s';\n" "$db" | mysql_sql)"
          if [ "$schema_present" = 0 ]; then
            printf 'Verified retired migration %s\n' "$version"
            continue
          fi
          [ "${retired##*:}" = prepared ] || { printf 'Retired schema unexpectedly exists: %s\n' "$db" >&2; exit 65; }
        fi
      fi
      ;;
  esac
  # These literal identifiers come only from the closed, validated manifest above.
  exists="$(printf "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='%s' AND table_name='bk_schema_migration';\n" "$db" | mysql_sql)"
  if [ "$exists" = 1 ]; then
    previous="$(printf "SELECT CONCAT(file_sha256, ':', check_sha256) FROM %s.bk_schema_migration WHERE migration_id='%s';\n" "$db" "$version" | mysql_sql)"
    [ -z "$previous" ] || [ "$previous" = "$checksum:$check_checksum" ] || { printf 'Applied migration checksum changed: %s\n' "$version" >&2; exit 65; }
  fi
  if [ "$phase" = r01-t05-reader ] || [ "$phase" = r01-t05-services ]; then
    [ "$exists" = 1 ] || exit 65
    # 凭据仅从受限目录读入，不允许在 shell 跟踪、命令行或失败日志中出现。
    set +x
    source "$ROOT/scripts/deploy/r01-t05-reader.sh"
    apply_t05_reader
    continue
  fi
  if [ "$phase" = r01-t05 ]; then
    [ "$exists" = 1 ] || exit 65
    apply=1
    if [ -n "${previous:-}" ]; then apply=0; fi
    # 源、修订、回读检查和迁移登记同一事务。仅补已核对旧账本的缺行，不触发出站。
    {
      printf 'SET @t05_apply=%s;\nSET @t05_source=CONVERT(0x' "$apply"
      od -An -v -tx1 "$t05_source" | tr -d ' \r\n'
      printf ' USING utf8mb4);\nSET @t05_history=CONVERT(0x'
      od -An -v -tx1 "$t05_history" | tr -d ' \r\n'
      printf ' USING utf8mb4);\n'
      cat "$ROOT/$file"
      printf '\nINSERT INTO t05_guard\n'
      cat "$ROOT/$check"
      if [ "$apply" = 1 ]; then
        printf "\nINSERT INTO bk_schema_migration(migration_id,file_sha256,check_sha256) VALUES ('%s','%s','%s');\n" "$version" "$checksum" "$check_checksum"
      fi
      printf '\nCOMMIT;\n'
    } | mysql_sql >/dev/null
    printf 'Verified %s apply=%s\n' "$version" "$apply"
    unset previous
    continue
  fi
  if [ "$MODE" = r01-t05 ] && [ -n "${previous:-}" ]; then
    [ "$(mysql_sql < "$ROOT/$check")" = 1 ] || exit 65
  fi
  # A later migration may deliberately supersede an earlier migration's postcondition.
  # Once the exact files are recorded, do not replay them or re-check that historical state.
  if [ -n "${previous:-}" ]; then
    printf 'Verified previously applied %s\n' "$version"
    unset previous
    continue
  fi
  # Fresh-only files never replay historical platform seed rows on an existing volume.
  if [ "$phase" = upgrade ] || [ -z "${previous:-}" ]; then
    if [ "$version" = platform-operations-runtime-credentials-20261105-v1 ]; then
      if [ -n "$CONTAINER" ]; then
        app_password="$(docker exec "$CONTAINER" sh -c 'printf "%s" "${PLATFORM_OPERATIONS_DB_PASSWORD:-}"')"
        source_password="$(docker exec "$CONTAINER" sh -c 'printf "%s" "${PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD:-}"')"
      else
        app_password="${PLATFORM_OPERATIONS_DB_PASSWORD:-}"
        source_password="${PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD:-}"
      fi
      [ -n "$app_password" ] && [ -n "$source_password" ] || {
        printf '%s\n' 'Platform Operations database credentials must be set in .env before migration 700' >&2
        exit 64
      }
      unset app_password source_password
    fi
    # rag_control creates its own new database; all other targets must already exist.
    if [ "$phase" = rag-dev ]; then
      # 只把专用密码送入本次建号连接，不回显、不写命令行。
      { printf "SET @rag_dev_password='%s';\n" "$RAG_DEV_MYSQL_PASSWORD"; cat "$ROOT/$file"; } | mysql_sql >/dev/null
    elif [ "$db" = bk_rag ] || [ "$phase" = fresh ]; then
      mysql_sql < "$ROOT/$file" >/dev/null
    else
      { printf 'USE `%s`;\n' "$db"; while IFS= read -r line || [ -n "$line" ]; do printf '%s\n' "$line"; done < "$ROOT/$file"; } | mysql_sql >/dev/null
    fi
  fi
  # Each mysql_sql call opens a new connection; select the same target database
  # for schema checks that the migration was applied to.
  result="$( { printf 'USE `%s`;\n' "$db"; cat "$ROOT/$check"; } | mysql_sql )"
  [ "$result" = 1 ] || { printf 'Schema verification failed: %s\n' "$version" >&2; exit 65; }
  printf "CREATE TABLE IF NOT EXISTS %s.bk_schema_migration (migration_id VARCHAR(128) PRIMARY KEY, file_sha256 CHAR(64) NOT NULL, check_sha256 CHAR(64) NOT NULL, applied_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)); INSERT INTO %s.bk_schema_migration(migration_id,file_sha256,check_sha256) VALUES ('%s','%s','%s') ON DUPLICATE KEY UPDATE migration_id=migration_id;\n" "$db" "$db" "$version" "$checksum" "$check_checksum" | mysql_sql >/dev/null
  unset previous
  printf 'Verified %s\n' "$version"
done < "$MANIFEST"
