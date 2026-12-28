#!/usr/bin/env bash
# 仅由 native 单栈调用。同一合成真实交易、原审核、原 MQ 和站内展现，不跑 HR 其它分支。
trade_void_native_snapshot(){
    local id confirmation completion display new_show primary_right second_right notice decision
    read -r id confirmation completion display new_show primary_right second_right notice decision < <(
        python3 - "$w/completed-trade-void-witness.json" <<'PY'
import json,sys,uuid
q=json.load(open(sys.argv[1])); o=q['original']
ids=[o['decision'],q['final']['id'],q['trade']['completion_id'],q['view']['displayId'],q['pending']['decision'],
    o['siteRightIds'][1],o['siteRightIds'][2],o['receiptId']]
assert all(str(uuid.UUID(x))==x for x in ids)
n=str(q['notice']);assert n.isdecimal() and int(n)>0
print(*ids[:7],n,ids[7])
PY
    )
    [[ -n "$decision" ]]
    local exact
    exact="$(sale_mysql_root -e "
    SELECT v.confirmation_id,v.proposal_id,v.completion_id,v.proposer_user_id,v.reviewer_user_id,
           v.confirmed_ms,HEX(v.decision_digest),c.submission_id,c.hold_id,c.signing_revision,c.evidence_revision,
           HEX(c.content_digest),c.transferred_ms,c.confirmed_ms,c.actor_user_id,
           e.released_hold_id,e.revision_before,e.revision_after,e.listing_version_before,e.listing_version_after,e.status_record_id,e.index_event_id,
           m.display_id,m.decision_id,m.command_id,m.command_hash,m.snapshot_hash,m.shown_at_ms,
           n.id,n.idempotency_key,n.recipient_user_id,
           d.attempt_id,d.receipt_id,d.recorded_at,d.snapshot_hash,q.original_deadline_epoch,r.revoked_epoch,s.expires_epoch
      FROM bk_listing.listing_transfer_void_confirmation v
      JOIN bk_listing.listing_transfer_completion c ON c.completion_id=v.completion_id
      JOIN bk_listing.listing_transfer_void_effect e ON e.confirmation_id=v.confirmation_id AND e.completion_id=c.completion_id
          AND e.released_hold_id=c.hold_id AND e.revision_before=c.signing_revision AND e.revision_after=e.revision_before+1
      JOIN bk_listing.listing_signing_registration reg ON reg.signing_id=e.signing_id AND reg.status='CANCELLED' AND reg.registration_revision=e.revision_after
      JOIN bk_listing.listing_info l ON l.id=e.listing_id AND l.status='OFFLINE' AND l.version=e.listing_version_after
      JOIN bk_listing.listing_status_record s0 ON s0.id=e.status_record_id AND s0.listing_id=e.listing_id
          AND s0.action='TRANSFER_VOID_OFFLINE' AND s0.to_status='OFFLINE'
      JOIN bk_marketing.marketing_trade_case_site_display m ON BINARY m.void_confirmation_id=BINARY v.confirmation_id
          AND m.listing_id=c.listing_id
      JOIN bk_notification.notification_record n ON n.id=m.notice_id AND n.recipient_user_id=m.publisher_id
         AND BINARY n.idempotency_key=BINARY CONCAT('marketing-trade-case-void:',m.department_id,':',m.display_id,':',m.publisher_id)
      JOIN bk_marketing.marketing_hr_internal_case_mq_approval a ON a.decision_id=m.decision_id
      JOIN bk_marketing.marketing_hr_internal_case_mq_attempt q ON q.decision_id=a.decision_id
      JOIN bk_marketing.marketing_publication_delivery_attempt d ON d.attempt_id=q.attempt_id AND d.receipt_id=q.receipt_id
      JOIN bk_marketing.marketing_hr_internal_case_mq_right r ON r.right_id=a.image_right_id
      JOIN bk_marketing.marketing_hr_internal_case_mq_right s ON s.right_id=a.second_image_right_id
      WHERE v.confirmation_id='$confirmation' AND v.completion_id='$completion' AND v.proposer_user_id=101
          AND v.reviewer_user_id=229 AND NOT EXISTS(SELECT 1 FROM bk_listing.listing_signing_primary_hold h WHERE h.listing_id=e.listing_id AND h.hold_id=e.released_hold_id)
          AND m.display_id='$display' AND m.decision_id='$id'
          AND m.shown_at_ms<=v.confirmed_ms AND m.author_id=103 AND m.publisher_id=228 AND m.department_id=892 AND m.company_id=50
          AND n.id='$notice' AND n.recipient_user_id=228 AND n.channel='STATION' AND n.scene_code='MARKETING_TRADE_CASE_VOID'
          AND n.receiver_address IS NULL AND n.external_webhook IS NULL
          AND a.reviewer_id=227 AND d.actor_user_id=228 AND d.department_id=892 AND d.receipt_id='$decision' AND d.status='ENQUEUED'
          AND d.platform='PUBLICATION_MQ' AND d.external_id IS NULL AND r.right_id='$primary_right' AND r.revoked_epoch>0
          AND s.right_id='$second_right' AND s.revoked_epoch IS NULL")"
    [[ -n "$exact" && "$(printf '%s\n' "$exact" | wc -l)" == 1 ]]
    [[ "$(sale_mysql_root bk_listing -e 'SELECT CONCAT_WS(CHAR(58),(SELECT COUNT(*) FROM listing_transfer_completion),(SELECT COUNT(*) FROM listing_transfer_void_request),(SELECT COUNT(*) FROM listing_transfer_void_confirmation))')" == 1:1:1 ]]
    [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT_WS(CHAR(58),
          (SELECT COUNT(*) FROM marketing_trade_case_site_display),(SELECT COUNT(*) FROM marketing_hr_internal_case_mq_attempt),
          (SELECT COUNT(*) FROM marketing_publication_delivery_attempt),(SELECT COUNT(*) FROM marketing_campaign_account),
          (SELECT COUNT(*) FROM marketing_trade_draft_revision),
          (SELECT COUNT(*) FROM marketing_hr_internal_case_mq_approval a
               WHERE a.decision_id='$new_show'
                 AND NOT EXISTS(SELECT 1 FROM marketing_trade_case_site_display i WHERE i.decision_id=a.decision_id)
                 AND NOT EXISTS(SELECT 1 FROM marketing_hr_internal_case_mq_attempt j WHERE j.decision_id=a.decision_id)))")" == 1:1:1:0:3:1 ]]
    [[ "$(sale_mysql_root bk_notification -e "SELECT COUNT(*) FROM notification_record WHERE scene_code='MARKETING_TRADE_CASE_VOID'")" == 1 ]]
    printf '%s\n' "$exact"
}
verify_packaged_completed_trade_void(){
    local n
    for n in auth customer listing notification marketing gateway; do wait_frontend_mq_app_rpc "$n"; done
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" trade-void-warm
    for _ in $(seq 1 25); do
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_trade_case_site_display WHERE notice_id>0')" == 1 ]] && break
        sleep .3
    done
    trade_void_native_snapshot > "$w/completed-trade-void-physical-before"
    "${mq_java[@]}" "$p/PackagedHrInternalCaseMqBrokerRead.java" "$namesrv" "$topic" "$w/hr-case-mq-proof.json" completed-trade-void
    stop_packaged_apps
    kill "$redis_pid"
    wait "$redis_pid" || true
    redis_pid=
    [[ ! -e "$w/dump.rdb" && ! -e "$w/appendonlydir" ]]
    restart_sale_mysql
    start_sale_redis cold
    app_stage=-completed-trade-void-cold
    for n in auth customer listing notification marketing memory agent gateway; do
        launch_packaged_app "$n"
        wait_frontend_mq_app_rpc "$n"
    done
    python3 "$p/packaged-formal-hr-probe.py" "$gwport" "$w" trade-void-cold
    trade_void_native_snapshot > "$w/completed-trade-void-physical-after"
    diff -q "$w/completed-trade-void-physical-before" "$w/completed-trade-void-physical-after"
    "${mq_java[@]}" "$p/PackagedHrInternalCaseMqBrokerRead.java" "$namesrv" "$topic" "$w/hr-case-mq-proof.json" completed-trade-void
    printf '%s\n' 'TRADE_VOID_NATIVE_COLD_PHYSICAL_PARITY_ONE_SITE_NOTICE_ONE_BROKER_ACK_NO_EXTERNAL_OK'
}
