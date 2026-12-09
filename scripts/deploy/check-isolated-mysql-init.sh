#!/usr/bin/env bash
# Only the ephemeral test project is started, verified, and removed.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"
command -v openssl >/dev/null
docker compose version >/dev/null
nonce="$(openssl rand -hex 12)"
compose=(docker compose --project-name "bk-initcheck-${nonce}" --file docker/mysql/compose.init-check.yml)
export MYSQL_ROOT_PASSWORD="$(openssl rand -hex 32)"
export PLATFORM_OPERATIONS_DB_PASSWORD="$(openssl rand -hex 32)"
export PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD="$(openssl rand -hex 32)"
cleanup() {
    status=$?
    trap - EXIT
    if [ "$status" -ne 0 ]; then
        # Init errors can display transformed credentials from SQL. Print only migration status markers.
        "${compose[@]}" logs --no-color mysql 2>/dev/null | grep -E 'Verified |Schema verification failed:|credentials must be set.*migration 700' | tail -35 >&2 || true
    fi
    "${compose[@]}" down --volumes >/dev/null || status=1
    exit "$status"
}
trap cleanup EXIT
"${compose[@]}" up --wait --wait-timeout 540 >/dev/null
# The official entrypoint runs the manifest only during first initialization. Clean health must follow
# that run; compare every expected ledger marker before restarting (not just the health response).
expected="$(awk -F'\t' '$1 ~ /^[0-9]+$/ {print $3}' docker/mysql/init-manifest.tsv | LC_ALL=C sort)"
actual="$("${compose[@]}" logs --no-color mysql |
    sed -nE 's/^.*[|] Verified (retired migration |previously applied )?([a-z0-9-]+)[[:space:]]*$/\2/p' |
    LC_ALL=C sort)"
if [ -z "$expected" ] || [ "$actual" != "$expected" ]; then
    echo 'Fresh initialization did not verify the entire manifest' >&2
    diff -u <(printf '%s\n' "$expected") <(printf '%s\n' "$actual") >&2 || true
    exit 1
fi
"${compose[@]}" restart mysql >/dev/null
"${compose[@]}" up --wait --wait-timeout 120 >/dev/null
# Do not use --container here: the managed runner reserves that route for the dev project.
# Execute against the disposable container socket only. A new "Verified <id>" indicates a replay.
verified="$("${compose[@]}" exec -T mysql env BK_INIT_ROOT=/opt/bk-init bash /opt/bk-init/scripts/deploy/run-init-manifest.sh --mode fresh 2>/dev/null)"
persisted="$(sed -nE 's/^Verified (retired migration |previously applied )([a-z0-9-]+)$/\2/p' <<<"$verified" | LC_ALL=C sort)"
if [ "$persisted" != "$expected" ]; then
    echo 'MySQL restart did not retain the complete migration ledger' >&2
    diff -u <(printf '%s\n' "$expected") <(printf '%s\n' "$persisted") >&2 || true
    exit 1
fi
printf 'Verified %s MySQL migrations and retained ledger after restart.\n' "$(wc -l <<<"$expected" | tr -d ' ')"
