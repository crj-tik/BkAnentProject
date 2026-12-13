#!/usr/bin/env bash
# 专用环回复核当前过户完成事实；不启动业务应用，不签发或办理交接。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
umask 077
[[ "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
w="$(mktemp -d /tmp/bk-listing-handoff-facts.XXXXXXXX)"
logs="${BK_LISTING_HANDOFF_FACT_LOG_DIR:-$(mktemp -d /tmp/bk-listing-handoff-facts-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup() {
    if [[ -n "$sale_mysql_pid" ]]; then
        kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" 2>/dev/null || true
    fi
    rm -rf -- "$w"
}
trap cleanup EXIT
native_listing=false
native_customer=false
native_auth=false
native_internal=false
source "$root/scripts/verification/packaged-sale-native-mysql.sh"
start_sale_mysql > "$logs/native-manifest.log"
cat "$logs/native-manifest.log"

# 探针需要空白专用库、随机标记和两套权限；事实查询只能使用 SELECT 账号。
write_secret="$(openssl rand -hex 32)"
read_secret="$(openssl rand -hex 32)"
marker="$(openssl rand -hex 32)"
sale_mysql_root bk_listing <<SQL
CREATE USER 'bk_listing_fact_writer'@'127.0.0.1' IDENTIFIED BY '$write_secret';
CREATE USER 'bk_listing_fact_reader'@'127.0.0.1' IDENTIFIED BY '$read_secret';
GRANT SELECT, INSERT, UPDATE, DELETE ON bk_listing.* TO 'bk_listing_fact_writer'@'127.0.0.1';
GRANT SELECT ON bk_listing.* TO 'bk_listing_fact_reader'@'127.0.0.1';
CREATE TABLE bk_listing_handoff_probe_marker (nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_listing_handoff_probe_marker VALUES ('$marker');
SQL
BK_LISTING_HANDOFF_FACT_TEST_PORT="$mysql_port" BK_LISTING_HANDOFF_FACT_WRITE_SECRET="$write_secret" \
  BK_LISTING_HANDOFF_FACT_READ_SECRET="$read_secret" BK_LISTING_HANDOFF_FACT_MARKER="$marker" \
  "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl listing-master-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=ListingHandoffCompletedFactsTest test > "$logs/native-mysql-facts.log" 2>&1
grep -Fx LISTING_HANDOFF_EXACT_COMPLETION_FACT_MYSQL_OK "$logs/native-mysql-facts.log"
