# 只用于当前隔离运行；不动真实账号、正式配置或外部渠道。
prepare_derivative_inbox() {
    derivative_marketing_yaml="  derivative-withdrawal:
    notice-preparation-enabled: true
    notice-dispatch-enabled: true
    notice-scan-delay-ms: 1000
    notice-dispatch-delay-ms: 1000
    notice-key-id: marketing-derivative-rehearsal
    notice-private-key-file: $w/marketing-derivative.pem"
    local n=com.bkanent.common.rpc.NotificationRpcService a=com.bkanent.common.rpc.AuthPermissionRpcService
    derivative_marketing_rpcs=("-D$n=dubbo://[::1]:$notificationrpc/$n?serialization=fastjson2"
                            "-D$a=dubbo://[::1]:$authrpc/$a?serialization=fastjson2")
    local uid="c8cf9f8d-0d81-449c-ad4d-c3e65faa17c0" hash
    hash="$(printf '隔离原生成图锚' | sha256sum | cut -d' ' -f1)"
    printf '%s %s\n' "$uid" "$hash" > "$w/derivative-root"
    sale_mysql_root <<SQL
INSERT IGNORE INTO bk_auth.auth_role_permission(role_id,permission_code)
SELECT actor.role_id, p.permission_code FROM (SELECT 11 role_id UNION ALL SELECT 12 UNION ALL SELECT 13) actor
JOIN bk_auth.auth_permission p ON p.permission_code IN ('marketing.draft.write.own','notification.message.read.own');
INSERT INTO bk_auth.user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
SELECT 190,'pilot-derivative-sibling',password_hash,'隔离同公司兄弟分支','BROKER',tenant_code,0 FROM bk_auth.user_account WHERE id=105;
INSERT INTO bk_auth.auth_user_authorization_state(user_id,status) VALUES(190,'ACTIVE');
INSERT INTO bk_auth.auth_user_role(user_id,role_id) VALUES(190,13);
INSERT INTO bk_auth.auth_org_membership(user_id,org_id,is_primary) VALUES(190,81,1);
INSERT INTO bk_auth.auth_user_business_identity VALUES(190,'BROKER',490);
SQL
    if [[ "${derivative_site_probe:-0}" == 1 ]]; then
        # 整案根图会走签名 Media 与真实出版；这里只准备另一个隔离兄弟分支人员。
        sale_mysql_root <<'SQL'
INSERT INTO bk_auth.user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
SELECT 191,'pilot-derivative-g2',password_hash,'隔离未受撤回的兄弟分支','BROKER',tenant_code,0 FROM bk_auth.user_account WHERE id=105;
INSERT INTO bk_auth.auth_user_authorization_state(user_id,status) VALUES(191,'ACTIVE');
INSERT INTO bk_auth.auth_user_role(user_id,role_id) VALUES(191,13);
INSERT INTO bk_auth.auth_org_membership(user_id,org_id,is_primary) VALUES(191,81,1);
INSERT INTO bk_auth.auth_user_business_identity VALUES(191,'BROKER',491);
SQL
        return
    fi
    sale_mysql_root <<SQL
INSERT INTO bk_marketing.marketing_draft_image_batch(batch_id,owner_user_id)
VALUES ('1bff7980-01af-4890-b5c9-a3889508d89a',103);
INSERT INTO bk_marketing.marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash)
VALUES ('1bff7980-01af-4890-b5c9-a3889508d89a','27ca6b97-9ec7-4308-bd5f-83d27312064d','$uid',1,'$hash');
SQL
}
derivative_inbox_join() {
    sale_mysql_root -e "
SELECT p.revocation_id,p.publication_id,p.creator_user_id,n.id
FROM bk_marketing.marketing_derivative_notice_pending p
JOIN bk_marketing.marketing_derivative_notice_delivery d ON d.publication_id=p.publication_id
JOIN bk_notification.notification_record n ON n.id=d.notification_id AND n.recipient_user_id=p.creator_user_id
 AND BINARY n.idempotency_key=BINARY CONCAT('marketing-derivative-withdrawal:',p.publication_id,':',p.creator_user_id)
 AND n.channel='STATION' AND n.receiver_address IS NULL AND n.external_webhook IS NULL
ORDER BY p.creator_user_id;"
}
verify_derivative_inbox() {
    python3 "$p/packaged-derivative-inbox-probe.py" "$gwport" "$w/pass" "$w/derivative-root" "$w/derivative-proof" warm
    local before after name
    for _ in $(seq 1 30); do
        before="$(derivative_inbox_join)"
        [[ "$(printf '%s\n' "$before" | wc -l)" == 2 ]] && break
        sleep .25
    done
    [[ "$(printf '%s\n' "$before" | wc -l)" == 2 ]]
    [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_notification.notification_record')" == 2 ]]
    stop_packaged_apps
    # 仅注入隔离丢 ACK，保持原业务、站内原件、撤回和收件人不变。
    sale_mysql_root bk_marketing -e "UPDATE marketing_derivative_notice_delivery
       SET notification_id=NULL,acknowledged_at=NULL,lease_until=TIMESTAMP('2000-01-01 00:00:01') WHERE notification_id IS NOT NULL LIMIT 1"
    restart_sale_mysql
    app_stage=-derivative-cold
    for name in "${app_names[@]}"; do launch_packaged_app "$name"; wait_frontend_mq_app_rpc "$name"; done
    python3 "$p/packaged-derivative-inbox-probe.py" "$gwport" "$w/pass" "$w/derivative-root" "$w/derivative-proof" cold
    for _ in $(seq 1 40); do
        after="$(derivative_inbox_join)"
        [[ "$before" == "$after" ]] && break
        sleep .5
    done
    [[ "$before" == "$after" ]]
    [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_notification.notification_record')" == 2 ]]
    echo 'DERIVATIVE_G1_NATIVE_EXACT_TWO_ORIGINAL_ACKS_COLD_OK'
}
