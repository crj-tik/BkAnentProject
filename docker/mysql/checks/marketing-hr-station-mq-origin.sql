SELECT
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='marketing_hr_trade_draft_store_origin'
    AND column_name IN ('draft_id','revision_no','author_user_id','author_broker_id','company_id','store_id','content_digest','body_hash','auth_digest'))=9
  AND
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='marketing_hr_station_mq_origin'
    AND column_name IN ('attempt_id','receipt_id','task_id','message_id','actor_user_id','company_id','original_store_id','original_broker_id',
       'original_department_id','account_id','binding_version','draft_id','draft_revision','draft_digest','plan_id','plan_version','snapshot_hash',
       'payload_hash','source_kind','source_auth_digest','queue_auth_digest','authorized_until_epoch_s','written_at'))=23
  AND
  (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE() AND enforced='YES'
    AND ((table_name='marketing_hr_trade_draft_store_origin' AND constraint_name IN ('PRIMARY','fk_hr_trade_store_origin_revision','ck_hr_trade_store_origin_actor'))
      OR (table_name='marketing_hr_station_mq_origin' AND constraint_name IN ('PRIMARY','uk_hr_station_mq_receipt','fk_hr_station_mq_attempt',
          'fk_hr_station_mq_store_draft','ck_hr_station_mq_origin'))))=8
  AND
  (SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema=DATABASE()
       AND event_object_table IN ('marketing_hr_trade_draft_store_origin','marketing_hr_station_mq_origin'))=0 AS migration_ok;
