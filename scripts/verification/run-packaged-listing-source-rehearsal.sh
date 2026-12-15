#!/usr/bin/env bash
set -euo pipefail
mode="${1:---source-only}"
[[ $# -le 1 && ( "$mode" == --source-only || "$mode" == --case-rights || "$mode" == --case-mq || "$mode" == --actual-sale-mq || "$mode" == --actual-sale-mq-mysql-marketing || "$mode" == --actual-sale-mq-mysql-listing-marketing || "$mode" == --actual-sale-mq-mysql-business || "$mode" == --actual-sale-mq-mysql-auth || "$mode" == --actual-sale-mq-mysql-full || "$mode" == --actual-sale-mq-mysql-cold-api || "$mode" == --actual-sale-mq-mysql-rollback ) ]] || exit 64
cd "$(dirname "$0")/../.."
umask 077
registration_day_probe="${BK_LISTING_REGISTRATION_DAY_STORE_PROBE:-0}"
viewing_month_probe="${BK_VIEWING_MONTH_PROBE:-0}"
[[ "$viewing_month_probe" == 0 || ( "$viewing_month_probe" == 1 && "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
viewing_month_guard_probe="${BK_VIEWING_MONTH_GUARD_PROBE:-0}"
[[ "$viewing_month_guard_probe" == 0 || ( "$viewing_month_guard_probe" == 1 && "$viewing_month_probe" == 1 && -r "${BK_VIEWING_MONTH_BASELINE_CUSTOMER_JAR:-}" ) ]] || exit 64
own_viewing_month_probe="${BK_OWN_VIEWING_MONTH_PROBE:-0}"
[[ "$own_viewing_month_probe" == 0 || ( "$own_viewing_month_probe" == 1 && "$viewing_month_probe" == 1
    && "$viewing_month_guard_probe" == 0 ) ]] || exit 64
relist_owner_probe="${BK_RELIST_OWNER_REVISION_PROBE:-0}"
[[ "$relist_owner_probe" == 0 || ( "$relist_owner_probe" == 1 && "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
inquiry_day_probe="${BK_CUSTOMER_INQUIRY_DAY_STORE_PROBE:-0}"
inquiry_status_origin_probe="${BK_INQUIRY_STATUS_ORIGIN_PROBE:-0}"
[[ "$inquiry_status_origin_probe" == 0 || ( "$inquiry_status_origin_probe" == 1 && "$inquiry_day_probe" == 1 && "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
formal_appointment_day_probe="${BK_FORMAL_APPOINTMENT_DAY_STORE_PROBE:-0}"
[[ "$formal_appointment_day_probe" == 0 || ( "$formal_appointment_day_probe" == 1 && "$registration_day_probe" == 1
     && "$inquiry_day_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
[[ "$inquiry_day_probe" == 0 || ( "$inquiry_day_probe" == 1 && "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
signing_draft_day_probe="${BK_SIGNING_DRAFT_DAY_STORE_PROBE:-0}"
transfer_first_day_probe="${BK_TRANSFER_FIRST_DAY_STORE_PROBE:-0}"
transfer_correction_day_probe="${BK_TRANSFER_CORRECTION_DAY_STORE_PROBE:-0}"
single_signing_submit_day_probe="${BK_SINGLE_SIGNING_SUBMIT_DAY_STORE_PROBE:-0}"
dual_registration_day_probe="${BK_DUAL_REGISTRATION_DAY_STORE_PROBE:-0}"
single_resubmit_day_probe="${BK_SINGLE_RESUBMIT_DAY_STORE_PROBE:-0}"
dual_resubmit_day_probe="${BK_DUAL_RESUBMIT_DAY_STORE_PROBE:-0}"
[[ "$dual_resubmit_day_probe" == 0 || ( "$dual_resubmit_day_probe" == 1 && "$dual_registration_day_probe" == 1 ) ]] || exit 64
[[ "$single_resubmit_day_probe" == 0 || ( "$single_resubmit_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 && "$transfer_first_day_probe" == 0 && "$transfer_correction_day_probe" == 0 && "$single_signing_submit_day_probe" == 0 && "$dual_registration_day_probe" == 0 ) ]] || exit 64
[[ "$dual_registration_day_probe" == 0 || ( "$dual_registration_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 && "$transfer_first_day_probe" == 0 && "$transfer_correction_day_probe" == 0 && "$single_signing_submit_day_probe" == 0 ) ]] || exit 64
[[ "$single_signing_submit_day_probe" == 0 || ( "$single_signing_submit_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 && "$transfer_first_day_probe" == 0 && "$transfer_correction_day_probe" == 0 ) ]] || exit 64
[[ "$transfer_correction_day_probe" == 0 || ( "$transfer_correction_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 && "$transfer_first_day_probe" == 0 ) ]] || exit 64
[[ "$transfer_first_day_probe" == 0 || ( "$transfer_first_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 ) ]] || exit 64
[[ "$signing_draft_day_probe" == 0 || ( "$signing_draft_day_probe" == 1 && "$registration_day_probe" == 1 ) ]] || exit 64
[[ "$registration_day_probe" == 0 || ( "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
root="$PWD"
p="$root/scripts/verification"
native_marketing=false
native_listing=false
native_customer=false
native_auth=false
native_internal=false
case_findings="${BK_CASE_FINDINGS_PROBE:-0}"
case_double_image="${BK_CASE_DOUBLE_IMAGE_PROBE:-0}"
case_group_replacement="${BK_CASE_GROUP_REPLACEMENT_PROBE:-0}"
case_group_pending="${BK_CASE_SUPERVISOR_GROUP_PENDING_PROBE:-0}"
case_group_submit="${BK_CASE_SUPERVISOR_GROUP_SUBMIT_PROBE:-0}"
case_group_decide="${BK_CASE_SUPERVISOR_GROUP_DECIDE_PROBE:-0}"
case_private_import="${BK_PRIVATE_IMAGE_IMPORT_PROBE:-0}"
if [[ "$case_private_import" == 1 && "$mode" != --actual-sale-mq-mysql-full ]]; then exit 64; fi
case_group_queue_loss="${BK_CASE_GROUP_QUEUE_LOSS_PROBE:-0}"
appointment_inbox="${BK_LISTING_APPOINTMENT_INBOX_PROBE:-0}"
[[ "$appointment_inbox" == 0 || ( "$appointment_inbox" == 1 && "$mode" == --actual-sale-mq-mysql-auth ) ]] || exit 64
viewing_inbox_chain="${BK_VIEWING_INBOX_CHAIN_PROBE:-0}"
[[ "$viewing_inbox_chain" == 0 || ( "$viewing_inbox_chain" == 1 && "$mode" == --source-only
    && "$appointment_inbox" == 0 && "$registration_day_probe" == 0 ) ]] || exit 64
derivative_inbox="${BK_DERIVATIVE_INBOX_PROBE:-0}"
[[ "$derivative_inbox" == 0 || ( "$derivative_inbox" == 1 && "$mode" == --source-only
    && "$viewing_inbox_chain" == 0 && "$appointment_inbox" == 0 && "$registration_day_probe" == 0 ) ]] || exit 64
[[ ( ( "$registration_day_probe" == 1 || "$viewing_inbox_chain" == 1 || "$derivative_inbox" == 1 ) && "${BK_LISTING_ORIGIN_LOCAL_TCP:-0}" == 1 )
    || "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]]
# 月内联验不启动营销、Broker 或第三方通道；只复用站内通知应用。
if [[ "$viewing_inbox_chain" == 1 || "$derivative_inbox" == 1 ]]; then appointment_inbox=1; fi
appointment_probe="${BK_CASE_APPOINTMENT_PROBE:-0}"
case_alternatives="${BK_CASE_ALTERNATIVES_PROBE:-0}"
case_selection="${BK_CASE_SELECTION_PROBE:-0}"
shared_draft="${BK_SHARED_DRAFT_UPGRADE_PROBE:-0}"
if [[ "$shared_draft" == 1 && "$mode" != --source-only ]]; then exit 64; fi
if [[ "$case_selection" == 1 ]]; then case_alternatives=1; fi
if [[ "$case_alternatives" == 1 && ( "$mode" != --actual-sale-mq-mysql-full || "$appointment_probe" == 1 ) ]]; then exit 64; fi
if [[ "$appointment_probe" == 1 && "$mode" != --actual-sale-mq-mysql-full ]]; then exit 64; fi
if [[ "$case_findings" == 1 && "$mode" != --actual-sale-mq-mysql-full ]]; then exit 64; fi
if [[ "$case_double_image" == 1 && "$mode" != --actual-sale-mq-mysql-full ]]; then
    [[ "$mode" == --actual-sale-mq-mysql-rollback && "$case_group_queue_loss" == 1 && "$case_group_pending" == 0 ]] || exit 64
fi
if [[ "$case_double_image" == 1 && "$case_findings" == 1 ]]; then exit 64; fi
if [[ "$case_group_replacement" != 0 ]]; then
    [[ "$case_double_image" == 1 && ( "$case_group_replacement" == 1 || "$case_group_replacement" == 2 ) ]] || exit 64
fi
if [[ "$case_group_pending" == 1 && "$case_double_image" != 1 ]]; then exit 64; fi
if [[ "$case_group_submit" == 1 && "$case_group_pending" != 1 ]]; then exit 64; fi
if [[ "$case_group_decide" == 1 && "$case_group_submit" != 1 ]]; then exit 64; fi
if [[ "$case_group_queue_loss" == 1 && ( "$case_double_image" != 1 || "$case_group_replacement" != 0 ) ]]; then exit 64; fi
onsale_mq_probe="${BK_ONSALE_MQ_PROBE:-0}"
# 在售支路只用独立空主题，不与过户、成交或其他专题共享发布事实。
if [[ "$onsale_mq_probe" != 0 ]]; then
    [[ "$onsale_mq_probe" == 1 && "$mode" == --actual-sale-mq-mysql-full && "$case_double_image" == 0
        && "$appointment_probe" == 0 && "$case_findings" == 0 && "$case_alternatives" == 0 && "$case_private_import" == 0 ]] || exit 64
fi
same_house_mq_probe="${BK_SAME_HOUSE_MQ_PROBE:-0}"
# 同房专项使用两条真实发布，不与其他专题的合成记录混跑。
if [[ "$same_house_mq_probe" != 0 ]]; then
    [[ "$same_house_mq_probe" == 1 && "$mode" == --actual-sale-mq-mysql-full
        && "$onsale_mq_probe" == 0 && "$case_double_image" == 0 && "$appointment_probe" == 0
        && "$case_findings" == 0 && "$case_alternatives" == 0 && "$case_private_import" == 0
        && "${BK_DRAFT_APPROVAL_RECOVERY_PROBE:-0}" == 0 && "${BK_DRAFT_RETURN_RESUBMIT_PROBE:-0}" == 0 ]] || exit 64
fi
onsale_revoke_probe="${BK_ONSALE_REVOKE_BEFORE_CONFIRM:-0}"
if [[ "$onsale_revoke_probe" != 0 ]]; then
    [[ "$onsale_revoke_probe" == 1 && "$onsale_mq_probe" == 1 ]] || exit 64
fi
if [[ -n "${BK_ONSALE_FRONTEND_DIR:-}" ]]; then
    [[ "$onsale_mq_probe" == 1 && "$onsale_revoke_probe" == 0 && -f "$BK_ONSALE_FRONTEND_DIR/src/api/marketingPublication.ts" ]] || exit 64
fi
approval_recovery_probe="${BK_DRAFT_APPROVAL_RECOVERY_PROBE:-0}"
draft_resubmit_probe="${BK_DRAFT_RETURN_RESUBMIT_PROBE:-0}"
expiry_probe="${BK_DRAFT_APPROVAL_EXPIRY_PROBE:-0}"
if [[ "$expiry_probe" != 0 ]]; then
    [[ "$expiry_probe" == 1 && "$mode" == --actual-sale-mq-mysql-full && "$onsale_mq_probe" == 0 && "$same_house_mq_probe" == 0
        && "$case_double_image" == 0 && "$appointment_probe" == 0 && "$case_findings" == 0
        && "$case_alternatives" == 0 && "$case_private_import" == 0 && "$approval_recovery_probe" == 0 && "$draft_resubmit_probe" == 0 ]] || exit 64
fi
image_resubmit_probe="${BK_DRAFT_IMAGE_RESUBMIT_PROBE:-0}"
if [[ "$image_resubmit_probe" != 0 ]]; then
    [[ "$image_resubmit_probe" == 1 && "$draft_resubmit_probe" == 1 ]] || exit 64
fi
if [[ "$draft_resubmit_probe" != 0 ]]; then
    [[ "$draft_resubmit_probe" == 1 && "$approval_recovery_probe" == 0 ]] || exit 64
fi
if [[ "$approval_recovery_probe" != 0 || "$draft_resubmit_probe" == 1 ]]; then
    # 仅在完整合成库跑本人的审批权限变化，不叠加发布或其他业务夹具。
    [[ ( "$approval_recovery_probe" == 1 || "$draft_resubmit_probe" == 1 ) && "$mode" == --actual-sale-mq-mysql-full && "$onsale_mq_probe" == 0
        && "$case_double_image" == 0 && "$appointment_probe" == 0 && "$case_findings" == 0
        && "$case_alternatives" == 0 && "$case_private_import" == 0 ]] || exit 64
fi
cold_api=false
rollback_api=false
restore_write_probe="${BK_SALE_ROLLBACK_RESTORE_WRITE_PROBE:-0}"
# 恢复写入只用于单图隔离回切；双图历史回验继续全程只读。
if [[ "$restore_write_probe" != 0 ]]; then
    [[ "$restore_write_probe" == 1 && "$mode" == --actual-sale-mq-mysql-rollback && "$case_double_image" == 0 ]] || exit 64
fi
restore_mq_probe="${BK_SALE_ROLLBACK_RESTORE_MQ_PROBE:-0}"
if [[ "$restore_mq_probe" != 0 ]]; then
    # 恢复生产者仅适用于单图专用隔离演习，不能叠加只恢复写入的探针。
    [[ "$restore_mq_probe" == 1 && "$mode" == --actual-sale-mq-mysql-rollback && "$case_double_image" == 0
        && "$restore_write_probe" == 0 ]] || exit 64
fi
if [[ "$mode" == --actual-sale-mq-mysql-rollback ]]; then
    rollback_api=true
    source "$p/packaged-sale-readonly-rollback.sh"
    verify_sale_rollback_artifacts
fi
if [[ "$mode" == --actual-sale-mq-mysql-cold-api || "$same_house_mq_probe" == 1 ]]; then cold_api=true; fi
if [[ -n "${BK_SAME_HOUSE_BROWSER_PROBE:-}" ]]; then
    [[ "$same_house_mq_probe" == 1 ]] || exit 64
fi
if [[ "$mode" == --actual-sale-mq-mysql-full ]] || "$cold_api" || "$rollback_api"; then native_internal=true; fi
if [[ "$mode" == --actual-sale-mq-mysql-auth ]] || "$native_internal"; then native_auth=true; fi
if [[ "$mode" == --actual-sale-mq-mysql-business ]] || "$native_auth"; then native_customer=true; fi
if [[ "$mode" == --actual-sale-mq-mysql-listing-marketing ]] || "$native_customer"; then native_listing=true; fi
if [[ "$mode" == --actual-sale-mq-mysql-marketing ]] || "$native_listing"; then
    native_marketing=true
    mode=--actual-sale-mq
    source "$p/packaged-sale-native-mysql.sh"
fi
if [[ "$registration_day_probe" == 1 || "$viewing_inbox_chain" == 1 || "$derivative_inbox" == 1 ]]; then
    native_auth=true; native_customer=true; native_listing=true; native_marketing=true
    source "$p/packaged-sale-native-mysql.sh"
fi
live_sale=false
if [[ "$mode" == --actual-sale-mq ]]; then
    live_sale=true
    source "$p/packaged-sale-runtime.sh"
fi
w="$(mktemp -d /tmp/bk-listing-source.XXXXXXXX)"
if [[ "$case_alternatives" == 1 ]]; then
    printf 'isolated\n' > "$w/case-alternatives-enabled"
fi
if [[ "$case_selection" == 1 ]]; then
    printf 'isolated\n' > "$w/case-selection-enabled"
fi
logs="${BK_LISTING_SOURCE_LOGDIR:-$(mktemp -d /tmp/bk-listing-logs.XXXXXXXX)}"
mkdir -p "$logs" "$w/lib"
pids=()
app_names=()
declare -A app_pids=()
app_stage=
launch_packaged_app() {
    local name="$1"
    shift
    local -n stored="packaged_${name}_argv"
    "${stored[@]}" "$@" > "$logs/$name$app_stage.log" 2>&1 & app_pids["$name"]=$!
}
wait_frontend_mq_app_rpc() {
    local name="$1" port
    case "$name" in
        auth) port="$authrpc" ;;
        customer) port="$customerrpc" ;;
        listing) port="$listingrpc" ;;
        notification) port="$notificationrpc" ;;
        gateway) [[ "$appointment_inbox" == 1 ]] || return 0; port="$gwport" ;;
        marketing) port="$marketingrpc" ;;
        memory) port="$memoryrpc" ;;
        agent) port="$agentrpc" ;;
        *) return 0 ;;
    esac
    # 前端入队演习分段等端口，不改变生产 RPC 超时；业务前仍需 HTTP 与签名只读探活。
    python3 - "$name" "$port" "${app_pids[$name]}" <<'PYWAIT'
import os, socket, sys, time
name, port, pid = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
deadline = time.monotonic() + 180
while time.monotonic() < deadline:
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        sys.exit(f"隔离服务启动提前退出：{name}")
    try:
        with socket.create_connection(("127.0.0.1" if name == "gateway" else "::1", port), 1):
            print(f"FRONTEND_ONSALE_LOCAL_RPC_READY {name}", flush=True)
            break
    except OSError:
        time.sleep(1)
else:
    sys.exit(f"隔离服务分段启动未就绪：{name}")
PYWAIT
}
register_packaged_app() {
    local name="$1"; shift
    [[ "$name" =~ ^[a-z]+$ ]]
    declare -ga "packaged_${name}_argv"
    local -n stored="packaged_${name}_argv"
    stored=("$@")
    app_names+=("$name")
    launch_packaged_app "$name"
    if [[ -n "${BK_ONSALE_FRONTEND_DIR:-}" || "$appointment_inbox" == 1 || "$registration_day_probe" == 1 ]]; then wait_frontend_mq_app_rpc "$name"; fi
}
stop_packaged_apps() {
    local name
    local selected=("$@")
    if [[ ${#selected[@]} -eq 0 ]]; then selected=("${!app_pids[@]}"); fi
    for name in "${selected[@]}"; do kill "${app_pids[$name]}" 2>/dev/null || true; done
    for name in "${selected[@]}"; do
        wait "${app_pids[$name]}" || true
        unset 'app_pids[$name]'
    done
}
stop() {
    local pid
    for pid in "${app_pids[@]}" "${pids[@]}" ${redis_pid:-} ${broker:-} ${ns:-} ${sale_mysql_pid:-}; do kill "$pid" 2>/dev/null || true; done
    wait 2>/dev/null || true
    rm -rf -- "$w"
}
trap stop EXIT
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
jar_bin="${JAVA_HOME:+$JAVA_HOME/bin/}jar"
java_env=(env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1)
java_local=("${java_env[@]}" "$java_bin")
if [[ -n "${BK_ONSALE_FRONTEND_DIR:-}" || "$appointment_inbox" == 1 || "$registration_day_probe" == 1 ]]; then
    # 仅限制并行隔离制品的资源占用，保留各层的正式超时与鉴权。
    java_local+=(-Xmx512m -XX:ActiveProcessorCount=3 -XX:+UseSerialGC)
fi
authjar="$root/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar"
(cd "$w/lib"; "$jar_bin" xf "$authjar" BOOT-INF/lib)
if [[ "$registration_day_probe" == 1 ]]; then (cd "$w/lib"; "$jar_bin" xf "$authjar" BOOT-INF/classes); fi
cp="$w/lib/BOOT-INF/lib/*"
h2=( "$w"/lib/BOOT-INF/lib/h2-*.jar )
openssl rand -hex 25 > "$w/pass"
openssl rand -hex 32 > "$w/customer-shared"
openssl rand -hex 32 > "$w/marketing-shared"
key_types=(auth gateway listing customer)
if [[ "$registration_day_probe" == 1 ]]; then key_types+=(listing-day-store); fi
if [[ "$inquiry_day_probe" == 1 ]]; then key_types+=(customer-inquiry-day); fi
if [[ "$formal_appointment_day_probe" == 1 ]]; then key_types+=(formal-appointment-day); fi
if [[ "$signing_draft_day_probe" == 1 || "$single_signing_submit_day_probe" == 1 ]]; then key_types+=(listing-draft-day-store); fi
if [[ "$single_signing_submit_day_probe" == 1 || "$dual_registration_day_probe" == 1 || "$single_resubmit_day_probe" == 1 ]]; then key_types+=(listing-single-sign-submit); fi
if [[ "$single_resubmit_day_probe" == 1 ]]; then key_types+=(listing-single-sign-resubmit); fi
if [[ "$dual_registration_day_probe" == 1 ]]; then key_types+=(listing-dual-registration); fi
if [[ "$dual_resubmit_day_probe" == 1 ]]; then key_types+=(listing-dual-resubmit); fi
if [[ "$transfer_first_day_probe" == 1 || "$transfer_correction_day_probe" == 1 ]]; then key_types+=(listing-transfer-first-store); fi
if [[ "$transfer_correction_day_probe" == 1 ]]; then key_types+=(listing-transfer-correction-store); fi
if [[ "$appointment_inbox" == 1 ]]; then key_types+=(notification listing-notice); fi
if [[ "$derivative_inbox" == 1 ]]; then key_types+=(marketing-derivative); fi
if "$live_sale"; then key_types+=(agent marketing); fi
for type in "${key_types[@]}"; do
    openssl genpkey -algorithm ED25519 -out "$w/$type.pem"
    openssl pkey -in "$w/$type.pem" -pubout -outform DER | base64 -w0 > "$w/$type.pub"
done
db="jdbc:h2:file:$w/auth;MODE=MySQL;DATABASE_TO_UPPER=false"
listingdb="jdbc:h2:file:$w/listing;MODE=MySQL;DATABASE_TO_UPPER=false"
customerdb="jdbc:h2:file:$w/customer;MODE=MySQL;DATABASE_TO_UPPER=false"
auth_fixture=listing-source
[[ "$mode" == --source-only && "$transfer_first_day_probe" == 0 && "$transfer_correction_day_probe" == 0 && "$dual_registration_day_probe" == 0 && "$single_resubmit_day_probe" == 0 ]] || auth_fixture=listing-source-case
auth_args=()
if "$native_customer"; then auth_args=(customer-identity-updates); fi
if "$live_sale"; then prepare_live_sale_schema; fi
# 受管 DDL 仅投影 H2 集成验收所需的表；不会执行 MySQL 触发器或改线上库。
cp "$p/packaged-listing-fixtures/listing-h2.sql" "$w/listing.sql"
sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;/);/'   sql/migrations/20261210_listing_signing_collaboration.sql >> "$w/listing.sql"
cat >> "$w/listing.sql" <<'SQLDDL'
ALTER TABLE listing_info ALTER COLUMN total_price DECIMAL(16,6) NOT NULL;
CREATE TABLE listing_correction_record (
 id CHAR(36) PRIMARY KEY, listing_id BIGINT NOT NULL, operator_user_id BIGINT NOT NULL,
 previous_version BIGINT NOT NULL, resulting_version BIGINT NOT NULL,
 changed_fields JSON NOT NULL, occurred_at TIMESTAMP(6) NOT NULL, index_event_id VARCHAR(64) NOT NULL,
 UNIQUE(listing_id,resulting_version), FOREIGN KEY (listing_id) REFERENCES listing_info(id)
);
SQLDDL
cp "$p/packaged-listing-fixtures/customer-h2.sql" "$w/customer.sql"
cat "$p/packaged-listing-fixtures/customer-profiles.sql" >> "$w/customer.sql"
printf '%s\n' 'ALTER TABLE customer_profile ADD COLUMN identity_revision BIGINT NOT NULL DEFAULT 0;' >> "$w/customer.sql"
for migration in 20261209_customer_identity_attestation 20261209_customer_identity_revision; do
   sed -n '/^CREATE TABLE IF NOT EXISTS /,/^) ENGINE=/p' "sql/migrations/$migration.sql" | \
      sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB;/);/' >> "$w/customer.sql"
done
printf '%s\n' 'INSERT INTO customer_identity_key_guard(guard_id,key_fingerprint) VALUES (1,NULL);' >> "$w/customer.sql"
for m in buyer_confirmation seller_confirmation collaboration_registration; do
   sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB( DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci| DEFAULT CHARSET=utf8mb4)?;/);/' \
       "sql/migrations/20261210_listing_signing_$m.sql" >> "$w/listing.sql"
done
printf '%s\n' 'ALTER TABLE listing_signing_registration ADD COLUMN registered_company_id BIGINT;' >> "$w/listing.sql"
for m in 20261209_listing_signing_revision 20261209_listing_signing_cancellation 20261210_listing_transfer_return 20261210_listing_transfer_termination; do
   sed -n '/^CREATE TABLE IF NOT EXISTS /,/^) ENGINE=/p' "sql/migrations/$m.sql" | \
      sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB( DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci| DEFAULT CHARSET=utf8mb4)?;/);/' >> "$w/listing.sql"
done
openssl rand -base64 32 > "$w/identity-hmac"
openssl rand -hex 32 > "$w/inquiry-shared"
marketingdb="jdbc:h2:file:$w/marketing;MODE=MySQL"
: > "$w/marketing-db.yaml"
if "$native_marketing"; then
    start_sale_mysql
    if [[ "$registration_day_probe" == 0 && "$viewing_inbox_chain" == 0 && "$derivative_inbox" == 0 ]]; then
        BK_CASE_FINDINGS_PROBE="$case_findings" BK_CASE_DOUBLE_IMAGE_PROBE="$case_double_image" \
            BK_CASE_GROUP_REPLACEMENT_PROBE="$case_group_replacement" python3 "$p/packaged-converted-case-fixture.py" seed "$w" | sale_mysql_root bk_marketing
    fi
else
for migration in 20261203_marketing_workflow_drafts 20261209_marketing_trade_draft \
    20261209_marketing_trade_draft_sale_origin 20261204_marketing_draft_image_candidates \
    20261204_marketing_draft_image_selection 20261204_marketing_draft_image_library \
    20261209_marketing_trade_image_candidate 20261209_marketing_trade_image_review_packet \
    20261212_marketing_trade_image_group_evidence 20261212_marketing_trade_image_group_submission \
    20261212_marketing_trade_image_group_confirmation \
    20261212_marketing_trade_image_group_decision \
    20261212_marketing_trade_image_group_right \
    20261212_marketing_trade_image_group_source_proof \
    20261212_marketing_trade_image_group_preview_handoff \
    20261212_marketing_trade_image_group_final_approval \
    20261209_marketing_trade_image_finding 20261209_marketing_trade_draft_correction \
    20261209_marketing_trade_draft_review 20261209_marketing_trade_draft_decision 20261210_marketing_trade_draft_return_reason \
    20261213_marketing_trade_draft_original_scope; do
    sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB[^;]*;/);/' "sql/migrations/$migration.sql" >> "$w/marketing.sql"
done
if [[ "$shared_draft" == 1 ]]; then
    for migration in 20261205_marketing_publication_image_update 20261207_marketing_publication_library_share_withdrawal; do
        sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB[^;]*;/);/' "sql/migrations/$migration.sql" >> "$w/marketing.sql"
    done
    cat "$p/packaged-listing-fixtures/shared-draft-upgrade.sql" >> "$w/marketing.sql"
fi
if ! "$live_sale"; then
# 旧稿仅作为可复现历史输入；不把这条夹具称为真实在售保存接口。
cat >> "$w/marketing.sql" <<'SQL'
INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision)
VALUES ('mwd-11111111-0000-4000-a000-000000000001',103,1);
INSERT INTO marketing_workflow_draft_revision(content_id,revision_no,content_hash,draft_json,listing_snapshot_json,created_at)
VALUES ('mwd-11111111-0000-4000-a000-000000000001',1,REPEAT('a',64),
'{"body":"合成旧在售私稿","listingSnapshot":{"status":"ON_SALE","listingRef":{"sourceSystem":"legacy-local","sourceId":"1"}}}',
'{"listingId":"1","listingStatus":"ON_SALE","askingPriceYuan":"9600000.01"}',CURRENT_TIMESTAMP);
SQL
fi
if [[ "$mode" != --source-only ]]; then
    for migration in 20261210_marketing_trade_image_internal_confirmation 20261026_marketing_campaign_lifecycle \
        20261204_campaign_department_authority 20261208_marketing_publication_pre_review_right \
        20261211_marketing_case_final_approval 20261204_marketing_publication_delivery 20261211_marketing_publication_mq; do
        sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB[^;]*;/);/' "sql/migrations/$migration.sql" >> "$w/marketing.sql"
    done
    python3 "$p/packaged-converted-case-fixture.py" seed "$w" >> "$w/marketing.sql"
fi
fi
seed_java=("${java_local[@]}")
if "$native_auth"; then seed_java=("${java_env[@]}" BK_SALE_AUTH_APP_PW="$auth_app_pw" "$java_bin"); fi
"${seed_java[@]}" -cp "$cp" "$p/GatewayAuthProbe.java" seed "$db" "$root/auth-service/src/main/resources/db/schema-h2.sql" "$w/pass" "$auth_fixture" "${auth_args[@]}" > "$logs/seed.log" 2>&1
if [[ "$onsale_mq_probe" == 1 || "$same_house_mq_probe" == 1 ]]; then
    # 用已有权限点给本轮合成经纪角色开计划与读回；不改变业务默认授权或账号绑定。
    sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role_permission(role_id,permission_code) VALUES
    (13,'marketing.campaign.prepare'),(13,'marketing.campaign.read');
SQL
fi
if [[ "$case_alternatives" == 1 ]]; then
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,m