#!/usr/bin/env bash
# 三个隔离进程各自保管私钥；只交换公钥和脱敏签名信封。一个原生 MySQL、另外两套 H2。
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$root"
umask 077
w="$(mktemp -d)"
log="${BK_HANDOFF_CASE_LOGDIR:-$w/log}"
mkdir -p "$w/bridge" "$w/auth" "$w/marketing" "$log"
auth_pid=
marketing_pid=
listing_pid=
stop() {
    for pid in "$auth_pid" "$marketing_pid" "$listing_pid"; do
        if [[ -n "$pid" ]]; then kill "$pid" 2>/dev/null || true; fi
    done
    for pid in "$auth_pid" "$marketing_pid" "$listing_pid"; do
        if [[ -n "$pid" ]]; then wait "$pid" 2>/dev/null || true; fi
    done
    rm -rf -- "$w"
}
trap stop EXIT
maven="${MAVEN_BIN:-mvn}"
selected=listing-master-service
if [[ "${BK_HANDOFF_CUSTOMER_CASE:-0}" == 1 ]]; then selected=customer-service; fi
modules="auth-service,$selected"
if [[ "${BK_HANDOFF_JOINT_CASE:-0}" == 1 ]]; then
    [[ "$selected" == customer-service ]]
    modules+=',listing-master-service'
fi
"$maven" -B -ntp "$@" -pl "$modules" -am -DskipTests package >"$log/package.log" 2>&1
tar --exclude='./.git' --exclude='./.work' --exclude='./runtime-logs' --exclude='*/target' -cf "$w/source.tar" .
tar -xf "$w/source.tar" -C "$w/auth"
tar -xf "$w/source.tar" -C "$w/marketing"
rm "$w/source.tar"
if [[ -z "${BK_HANDOFF_REAL_CASE_BRIDGE:-}" ]]; then
    export BK_HANDOFF_REAL_CASE_BRIDGE="$w/bridge"
fi
[[ -d "$BK_HANDOFF_REAL_CASE_BRIDGE" ]]
export BK_LISTING_HANDOFF_LOGDIR="$log/mysql"
"$maven" -B -ntp "$@" -f "$w/auth/pom.xml" -pl auth-service -am -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest='WorkStoreMembershipHistoryTest#finalizeScopeUsesAnExactAuditedGrantAndNeverBorrowsAnOldCase' test >"$log/auth.log" 2>&1 &
auth_pid=$!
(
    if [[ "${BK_HANDOFF_CUSTOMER_RECEIPT:-0}" == 1 || "${BK_HANDOFF_LISTING_PENDING_RECEIPT:-0}" == 1 || "${BK_HANDOFF_LISTING_DRAFT_RECEIPT:-0}" == 1 || "${BK_HANDOFF_PENDING_TRANSFER_REAL_ACK:-0}" == 1 ]]; then
        for _ in $(seq 1 1200); do
            [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/marketing-probe-db" ]] || break
            sleep .1
        done
        read -r BK_HANDOFF_MATERIAL_TEST_PORT BK_HANDOFF_MATERIAL_TEST_SECRET BK_HANDOFF_MATERIAL_TEST_MARKER \
            < "$BK_HANDOFF_REAL_CASE_BRIDGE/marketing-probe-db"
        rm -f -- "$BK_HANDOFF_REAL_CASE_BRIDGE/marketing-probe-db"
        export BK_HANDOFF_MATERIAL_TEST_PORT BK_HANDOFF_MATERIAL_TEST_SECRET BK_HANDOFF_MATERIAL_TEST_MARKER
    fi
    "$maven" -B -ntp "$@" -f "$w/marketing/pom.xml" -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
        -Dtest='MarketingHandoffMaterialCutTest#isolatedMarketingIssuesActualDepartmentCutForFinalizeScope' test
) >"$log/marketing.log" 2>&1 &
marketing_pid=$!
status=0
# 原生库保留在当前运行前台，两个独立签名 JVM 在后台候证。
if [[ "${BK_HANDOFF_CASE_PARTICIPANTS_ONLY:-0}" != 1 ]]; then
    if [[ "$selected" == customer-service ]]; then
        BK_INQUIRY_ORIGIN_LOGDIR="$log/mysql" bash scripts/verification/run-packaged-customer-inquiry-case-cold.sh >"$log/customer.log" 2>&1 || status=1
    else
        bash scripts/verification/run-packaged-listing-handoff-three-materials.sh >"$log/listing.log" 2>&1 || status=1
    fi
fi
if (( status != 0 )); then
    for pid in "$auth_pid" "$marketing_pid"; do kill "$pid" 2>/dev/null || true; done
fi
wait "$marketing_pid" || status=1
marketing_pid=
wait "$auth_pid" || status=1
auth_pid=
if (( status != 0 )); then
    tail -n 40 "$log/auth.log" "$log/marketing.log" "$log/listing.log" "$log/customer.log" 2>/dev/null || true
    exit "$status"
fi
grep -F HANDOFF_REAL_MARKETING_DEPARTMENT_CUT_NO_FINALIZATION_OK "$log/marketing.log"
grep -F HANDOFF_REAL_AUTH_TWO_SIGNERS_EXACT_CASE_SCOPE_OK "$log/auth.log"
if [[ "${BK_HANDOFF_CASE_PARTICIPANTS_ONLY:-0}" != 1 ]]; then
    if [[ "$selected" == customer-service && "${BK_HANDOFF_CUSTOMER_ASSET_ENUM:-0}" == 1 ]]; then
        grep -Fx HANDOFF_CUSTOMER_ORIGINAL_ASSET_TWO_STORES_MISSING_BLOCKED_NATIVE_OK "$log/customer.log"
        grep -Fx HANDOFF_CUSTOMER_ORIGINAL_ASSET_PERMIT_EXPIRED_DENIED_NATIVE_OK "$log/customer.log"
        grep -Fx HANDOFF_CUSTOMER_ORIGINAL_ASSET_EXISTING_CASE_BOARD_INCOMPLETE_OK "$log/marketing.log"
        grep -Fx HANDOFF_NATIVE_CUSTOMER_ORIGINAL_ASSET_COLD_READ_ONLY_OK "$log/customer.log"
        grep -Fx HANDOFF_CUSTOMER_AUTH_TWO_SIGNERS_REVOKED_READ_SCOPE_OK "$log/auth.log"
        if [[ "${BK_HANDOFF_CUSTOMER_ASSET_MOVE:-0}" == 1 ]]; then
            grep -Fx HANDOFF_REAL_AUTH_ACTIVE_STORE_MOVE_PAIRED_OLD_RECEIVER_REVOKED_OK "$log/auth.log"
            grep -Fx HANDOFF_CUSTOMER_ACTIVE_STORE_MOVE_ASSET_OLD_ONLY_COLD_OK "$log/customer.log"
            grep -Fx HANDOFF_MARKETING_ACTIVE_STORE_MOVE_ASSET_CASE_STILL_INCOMPLETE_OK "$log/marketing.log"
        fi
    elif [[ "$selected" == customer-service ]]; then
        grep -Fx HANDOFF_CUSTOMER_REAL_COLD_OPEN_INQUIRY_CASE_PROOF_OK "$log/customer.log"
        grep -Fx HANDOFF_CUSTOMER_UNPROVEN_ORIGIN_FAILS_CLOSED_OK "$log/customer.log"
    else
        grep -F HANDOFF_REAL_LISTING_DATABASE_CASE_PROOF_NO_MATERIAL_OK "$log/listing.log"
    fi
fi
if [[ "${BK_HANDOFF_CUSTOMER_RECEIPT:-0}" == 1 ]]; then
    grep -Fx HANDOFF_CUSTOMER_SUPPLEMENT_ACTUAL_REVIEWER_RECEIVER_RECEIPT_OK "$log/marketing.log"
fi
