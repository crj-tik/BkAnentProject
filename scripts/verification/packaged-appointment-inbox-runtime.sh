#!/usr/bin/env bash
# 仅本次回环隔离环境启用，复用原生 Auth、Gateway、Customer 和 Listing，不启动 Broker 或外部渠道。
prepare_appointment_inbox() {
    read -r notificationport notificationrpc < <(python3 - <<'PY'
import socket
with socket.socket() as http, socket.socket(socket.AF_INET6) as rpc:
    http.bind(("127.0.0.1", 0))
    rpc.bind(("::1", 0))
    print(http.getsockname()[1], rpc.getsockname()[1])
PY
)
    notification_audience=", notification-service"
    notification_gateway_audience="      notification-service: notification-service"
    notification_gateway_route="            - id: notification-service
              uri: http://127.0.0.1:$notificationport
              predicates: ['Path=/notifications,/notifications/**']"
    inbox_listing_yaml="  appointment-cancellation-inbox:
    enabled: true
    interval-ms: 1000
    key-id: listing-appointment-rehearsal
    private-key-file: $w/listing-notice.pem"
    local endpoint=com.bkanent.common.rpc.NotificationRpcService
    # 通知服务在此 RPC 采用当前默认 fastjson2；不借 Auth/Listing 的专用 ctor 编解码。
    notice_rpc_args=("-D$endpoint=dubbo://[::1]:$notificationrpc/$endpoint?serialization=fastjson2")
    local derivative_notice_yaml= derivative_caller_yaml=
    if [[ "${BK_DERIVATIVE_INBOX_PROBE:-0}" == 1 || "${BK_EXTERNAL_LOSS_INBOX_PROBE:-0}" == 1 ]]; then
        if [[ "${BK_EXTERNAL_LOSS_INBOX_PROBE:-0}" == 1 ]]; then
            derivative_notice_yaml="    marketing-rights-loss-enabled: true"
        else
            derivative_notice_yaml="    derivative-withdrawal-enabled: true"
        fi
        derivative_caller_yaml="      marketing-derivative-rehearsal:
        caller-service: marketing-content-service
        public-key: $(cat "$w/marketing-derivative.pub")"
    fi
    if [[ "${hr_trade_void_probe:-0}" == 1 ]]; then
        inbox_listing_yaml=""
        derivative_notice_yaml="    trade-case-void-enabled: true"
        derivative_caller_yaml="      marketing-trade-void-rehearsal:
        caller-service: marketing-content-service
        public-key: $(cat "$w/marketing-trade-void.pub")"
    fi
    local inbox_pw
    inbox_pw="$(openssl rand -hex 32)"
    sale_mysql_root <<SQL
CREATE USER 'bk_sale_inbox_app'@'127.0.0.1' IDENTIFIED BY '$inbox_pw';
GRANT SELECT,INSERT,UPDATE ON bk_notification.* TO 'bk_sale_inbox_app'@'127.0.0.1';
INSERT IGNORE INTO bk_auth.auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM bk_auth.auth_permission WHERE permission_code IN
 ('listing.viewing.appointment.read.own','notification.message.read.own','notification.message.mark-read.own');
INSERT IGNORE INTO bk_auth.auth_role_permission(role_id,permission_code)
SELECT 14,permission_code FROM bk_auth.auth_permission WHERE permission_code='notification.message.read.own';
SQL
    if [[ "${BK_VIEWING_INBOX_CHAIN_PROBE:-0}" == 1 ]]; then
        sale_mysql_root bk_auth <<'SQL'
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission WHERE permission_code IN
 ('customer.viewing.read.own','customer.viewing.write.own','customer.viewing.feedback.confirm.own','customer.temporary-buyer.read.own');
SQL
    fi
    printf 'spring:\n  datasource:\n    username: bk_sale_inbox_app\n    password: %s\n    driver-class-name: com.mysql.cj.jdbc.Driver\n' \
        "$inbox_pw" > "$w/notification-db.yaml"
    notificationdb="jdbc:mysql://127.0.0.1:$mysql_port/bk_notification?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
    cat > "$w/notification.yml" <<YML
service:
  identity:
    key-id: notification-rehearsal
    private-key-file: $w/notification.pem
a2a:
  auth:
    response-key-id: auth-rehearsal
    response-public-key: $(cat "$w/auth.pub")
  memory:
    key-id: notification-rehearsal
    private-key-file: $w/notification.pem
notification:
  workflow-events:
    enabled: false
  authorization:
    enabled: true
    listing-appointment-cancellation-enabled: true
    listing-signing-waitlist-enabled: $([[ "${sales22_waitlist_probe:-0}" == 0 ]] && echo false || echo true)
$derivative_notice_yaml
    authority-public-keys:
      auth-rehearsal: $(cat "$w/auth.pub")
    trusted-system-callers:
$derivative_caller_yaml
      listing-appointment-rehearsal:
        caller-service: listing-master-service
        public-key: $(cat "$w/listing-notice.pub")
YML
}

boot_appointment_inbox() {
    local auth_endpoint=com.bkanent.common.rpc.AuthPermissionRpcService permission_query=""
    # 与该原权限服务已实际导出的编码一致；不改站内签名校验或 Auth 合同。
    if [[ "${hr_trade_void_probe:-0}" == 1 || "${sales22_waitlist_probe:-0}" == 1 ]]; then permission_query="?serialization=fastjson2"; fi
    mapfile -t inbox_unused < <(names A2aBeaconRpcService MediaWorkerRpcService MemoryRpcService MemoryV2RpcService)
    boot notification-service notification "$notificationdb" "$notificationport" "$notificationrpc" "${inbox_unused[@]}" \
        "-D$auth_endpoint=dubbo://[::1]:$authrpc/$auth_endpoint$permission_query"
}

read_appointment_inbox_join() {
    sale_mysql_root -e "
SELECT CONCAT(n.source_type, ':', n.appointment_id, ':', n.appointment_actor_user_id, ':', n.notice_receipt_id)
FROM bk_listing.listing_signing_appointment_cancellation n
JOIN bk_notification.notification_record r ON r.id=n.notice_receipt_id AND r.recipient_user_id=n.appointment_actor_user_id
 AND r.idempotency_key=CONCAT('listing-appointment-cancel:', n.source_type, ':', n.appointment_id, ':', n.appointment_actor_user_id)
 AND r.channel='STATION' AND r.scene_code='LISTING_APPOINTMENT_CANCELLED_BY_SIGNING' AND r.read_status='UNREAD'
 AND r.send_status='SENT' AND r.receiver_address IS NULL AND r.external_webhook IS NULL
WHERE n.notice_status='DELIVERED';"
}

read_same_viewing_chain() {
    # 同预约、同咨询、同房、同独立批准，不认早于或等于审批时刻的实看。
    sale_mysql_root -e "
SELECT CONCAT_WS(':',a.approval_id,k.appointment_id,c.appointment_id,t.trip_id,f.revision_id)
FROM bk_listing.listing_signing_appointment_cancellation h
JOIN bk_listing.listing_signing_approval a ON a.approval_id=h.approval_id
JOIN bk_listing.listing_viewing_appointment c ON c.appointment_id=h.appointment_id AND c.listing_id=h.listing_id
JOIN bk_listing.listing_viewing_appointment k ON k.listing_id=c.listing_id AND k.inquiry_id=c.inquiry_id
   AND k.request_id='same-day-viewing-plan' AND k.actor_user_id=h.appointment_actor_user_id
JOIN bk_customer.customer_actual_viewing_trip t ON t.request_id='actual-viewing-same-approval-day'
   AND t.owner_user_id=k.actor_user_id
JOIN bk_customer.customer_actual_viewing_item i ON i.trip_id=t.trip_id AND i.listing_id=k.listing_id
   AND i.source_inquiry_id=k.inquiry_id AND i.time_basis='SIGNING_APPROVAL_DAY' AND i.occurred_ms>a.approved_ms
JOIN bk_customer.customer_actual_viewing_feedback f ON f.trip_id=i.trip_id AND f.listing_id=i.listing_id
   AND f.feedback_version=1 AND f.confirmed_ms>=i.occurred_ms
WHERE NOT EXISTS (SELECT 1 FROM bk_listing.listing_signing_appointment_cancellation x WHERE x.appointment_id=k.appointment_id);"
}
verify_appointment_inbox() {
    local before after name chain_before
    python3 "$p/packaged-appointment-inbox-probe.py" "$gwport" "$w/pass" "$w/appointment-inbox.json" create | tee -a "$logs/result.log"
    for _ in $(seq 1 20); do
        before="$(read_appointment_inbox_join)"
        [[ -z "$before" ]] || break
        sleep .25
    done
    [[ "$before" =~ ^FORMAL:[0-9a-f-]+:103:[1-9][0-9]*$ ]]
    [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_notification.notification_record')" == 1 ]]
    if [[ "${BK_VIEWING_INBOX_CHAIN_PROBE:-0}" == 1 ]]; then
        chain_before="$(read_same_viewing_chain)"
        [[ "$chain_before" =~ ^[0-9a-f-]+:[0-9a-f-]+:[0-9a-f-]+:[0-9a-f-]+:[0-9a-f-]+$ ]]
        [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_customer.customer_actual_viewing_item')" == 1 ]]
        [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_listing.listing_viewing_appointment')" == 2 ]]
    fi
    stop_packaged_apps
    # 模拟收件箱已提交但源未收到回执，不伪造新预约或通知。
    sale_mysql_root -e "
UPDATE bk_listing.listing_signing_appointment_cancellation
SET notice_status='PENDING',notice_receipt_id=NULL WHERE notice_status='DELIVERED';"
    # 不能经管道子 shell wait 主 shell 启动的数据库进程。
    restart_sale_mysql >> "$logs/result.log"
    app_stage=-inbox-cold
    for name in "${app_names[@]}"; do launch_packaged_app "$name"; wait_frontend_mq_app_rpc "$name"; done
    python3 "$p/packaged-appointment-inbox-probe.py" "$gwport" "$w/pass" "$w/appointment-inbox.json" replay | tee -a "$logs/result.log"
    for _ in $(seq 1 25); do
        after="$(read_appointment_inbox_join)"
        [[ "$before" != "$after" ]] || break
        sleep 1
    done
    [[ "$after" == "$before" ]]
    if [[ "${BK_VIEWING_INBOX_CHAIN_PROBE:-0}" == 1 ]]; then
        [[ "$(read_same_viewing_chain)" == "$chain_before" ]]
        [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_customer.customer_actual_viewing_item')" == 1 ]]
        echo 'VIEWING_ONE_APPROVAL_LEDGER_EXACT_COLD_OK' | tee -a "$logs/result.log"
    fi
    [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_notification.notification_record')" == 1 ]]
    if [[ -n "${BK_APPOINTMENT_INBOX_BROWSER_PROBE:-}" ]]; then
        node "$BK_APPOINTMENT_INBOX_BROWSER_PROBE" "$gwport" "$w/pass" < "$w/appointment-inbox.json"
        [[ "$(sale_mysql_root -e "SELECT COUNT(*) FROM bk_notification.notification_record WHERE read_status='READ' AND read_time IS NOT NULL")" == 1 ]]
        echo "PACKAGED_APPOINTMENT_INBOX_ONE_EXPLICIT_READ_OK" | tee -a "$logs/result.log"
    fi
    stop_packaged_apps
    echo "PACKAGED_APPOINTMENT_INBOX_TWO_DATABASES_ONE_ORIGINAL_RECEIPT_COLD_OK" | tee -a "$logs/result.log"
}
