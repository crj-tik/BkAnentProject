# 仅回环；合成原平台成功回执，不启动 Broker、客户端或任何外站。
prepare_external_loss_inbox() {
    local n=com.bkanent.common.rpc.NotificationRpcService a=com.bkanent.common.rpc.AuthPermissionRpcService
    derivative_marketing_rpcs=("-D$n=dubbo://[::1]:$notificationrpc/$n?serialization=fastjson2"
        "-D$a=dubbo://[::1]:$authrpc/$a?serialization=fastjson2")
    sale_mysql_root <<'SQL'
INSERT IGNORE INTO bk_auth.auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM bk_auth.auth_permission
WHERE permission_code IN ('marketing.campaign.publish','notification.message.read.own');
INSERT IGNORE INTO bk_auth.auth_user_business_identity VALUES(103,'DEPARTMENT',81);
INSERT INTO bk_marketing.marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
VALUES (7,'XIAOHONGSHU','isolated-external-loss','test-case-channel','REAL',1);
INSERT INTO bk_marketing.marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
VALUES (7,81,'isolated-external-loss','isolated-external-endpoint',101);
INSERT INTO bk_marketing.marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
VALUES (7,103,'PUBLISH',1,1,101);
SET @lost=UTC_TIMESTAMP(6)-INTERVAL 10 SECOND;
SET @published=@lost-INTERVAL 10 SECOND;
SET @img='e41f9d17-1bf0-4f27-ae5f-fb472daf5615';
INSERT INTO bk_marketing.marketing_publication_right
(right_id,account_id,binding_version,content_id,content_revision,content_hash,image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref,approved_at,revoked_by,revoked_at)
VALUES ('e25fa2ae-064a-4497-9bf4-688ead74d43d',7,1,'isolated-loss-draft',1,REPEAT('a',64),@img,1,REPEAT('b',64),'SALES_PROMOTION',101,'isolated-original-right',@published-INTERVAL 5 SECOND,101,@lost);
INSERT INTO bk_marketing.marketing_publication_delivery_attempt
(attempt_id,receipt_id,task_id,message_id,actor_user_id,department_id,account_id,binding_version,platform,plan_id,plan_version,snapshot_hash,content_id,content_revision,content_hash,status,attempt_version,lease_expires_at,external_id,created_at,recorded_at)
VALUES ('ca2fcb4e-fdb4-4bdd-b449-51aae3dccbe1','1b90d94d-a95c-4925-88b2-e82c3b255607',
        'isolated-original-loss','click',103,81,7,1,'XIAOHONGSHU','isolated-loss-plan',1,REPEAT('c',64),'isolated-loss-draft',1,REPEAT('a',64),
        'SUCCEEDED',3,@published+INTERVAL 10 SECOND,'isolated-original-post',@published-INTERVAL 1 SECOND,@published);
INSERT INTO bk_marketing.marketing_publication_delivery_use(attempt_id,image_uuid,image_version,image_hash,purpose,right_id)
VALUES ('ca2fcb4e-fdb4-4bdd-b449-51aae3dccbe1',@img,1,REPEAT('b',64),'SALES_PROMOTION','e25fa2ae-064a-4497-9bf4-688ead74d43d');
SQL
}
read_external_loss_inbox() {
    sale_mysql_root -e "
SELECT l.loss_id,n.id,a.receipt_id,a.external_id,a.status,n.recipient_user_id
FROM bk_marketing.marketing_publication_right_loss l
JOIN bk_marketing.marketing_publication_delivery_attempt a ON a.attempt_id=l.attempt_id
JOIN bk_notification.notification_record n ON BINARY l.disposition_evidence=BINARY CONCAT('station:',n.id)
WHERE l.status='NOTICE_COMPLETED' AND l.disposed_at<l.deadline AND a.status='SUCCEEDED'
  AND a.external_id='isolated-original-post' AND a.platform='XIAOHONGSHU'
  AND n.recipient_user_id=a.actor_user_id AND n.channel='STATION' AND n.send_status='SENT'
  AND n.scene_code='MARKETING_RIGHTS_LOSS' AND n.receiver_address IS NULL AND n.external_webhook IS NULL
  AND BINARY n.idempotency_key=BINARY CONCAT('marketing-rights-loss:',l.loss_id,':',a.actor_user_id);"
}
verify_external_loss_inbox() {
    local before= after= name
    for _ in $(seq 1 50); do
        before="$(read_external_loss_inbox)"
        [[ -n "$before" ]] && break
        sleep .3
    done
    [[ -n "$before" && "$(printf '%s\n' "$before" | wc -l)" == 1 ]]
    [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_notification.notification_record')" == 1 ]]
    echo 'EXTERNAL_LOSS_NOTICE_SIGNED_STATION_WARM_OK'
    stop_packaged_apps
    # 模拟 Marketing 未记回执；Notification 原收件箱内容和投递事实都不动。
    sale_mysql_root -e "UPDATE bk_marketing.marketing_publication_right_loss
       SET status='MANUAL_REQUIRED',disposition_evidence=NULL,disposed_at=NULL WHERE status='NOTICE_COMPLETED';"
    restart_sale_mysql
    app_stage=-external-loss-cold
    for name in "${app_names[@]}"; do launch_packaged_app "$name"; wait_frontend_mq_app_rpc "$name"; done
    for _ in $(seq 1 50); do
        after="$(read_external_loss_inbox)"
        [[ "$before" == "$after" ]] && break
        sleep .3
    done
    [[ "$before" == "$after" ]]
    [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_notification.notification_record')" == 1 ]]
    echo 'EXTERNAL_LOSS_NOTICE_SIGNED_ORIGINAL_STATION_ACK_COLD_OK'
}
