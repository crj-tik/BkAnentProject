SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_marketing' AND engine='InnoDB'
      AND table_name IN ('marketing_publication_delivery_attempt','marketing_publication_delivery_use')) = 2
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_delivery_attempt' AND non_unique=0
      AND ((index_name='uk_marketing_delivery_message' AND seq_in_index=1 AND column_name='task_id')
        OR (index_name='uk_marketing_delivery_message' AND seq_in_index=2 AND column_name='message_id')
        OR (index_name='uk_marketing_delivery_receipt' AND seq_in_index=1 AND column_name='receipt_id'))) = 3
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_delivery_attempt' AND index_name='idx_marketing_delivery_expiry'
      AND ((seq_in_index=1 AND column_name='status') OR (seq_in_index=2 AND column_name='lease_expires_at'))) = 2
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_delivery_use' AND index_name='uk_marketing_delivery_right' AND non_unique=0
      AND ((seq_in_index=1 AND column_name='right_id') OR (seq_in_index=2 AND column_name='attempt_id'))) = 2
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_delivery_use' AND constraint_name='fk_marketing_delivery_use_attempt'
      AND column_name='attempt_id' AND referenced_table_name='marketing_publication_delivery_attempt'
      AND referenced_column_name='attempt_id') = 1
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_delivery_attempt' AND constraint_type='CHECK' AND enforced='YES'
      AND constraint_name IN ('ck_marketing_delivery_lifecycle','ck_marketing_delivery_external_id')) = 2;
