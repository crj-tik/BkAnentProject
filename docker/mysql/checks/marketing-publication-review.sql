SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_marketing' AND engine='InnoDB'
      AND table_collation='ascii_bin'
      AND table_name IN ('marketing_publication_delivery_correction','marketing_publication_delivery_resend')) = 2
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing' AND non_unique=0
      AND table_name='marketing_publication_delivery_correction'
      AND ((index_name='PRIMARY' AND seq_in_index=1 AND column_name='correction_id')
        OR (index_name='uk_marketing_correction_attempt' AND seq_in_index=1 AND column_name='attempt_id')
        OR (index_name='uk_marketing_correction_attempt' AND seq_in_index=2 AND column_name='attempt_version')
        OR (index_name='uk_marketing_correction_command' AND seq_in_index=1 AND column_name='task_id')
        OR (index_name='uk_marketing_correction_command' AND seq_in_index=2 AND column_name='message_id'))) = 5
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing' AND non_unique=0
      AND table_name='marketing_publication_delivery_resend'
      AND ((index_name='PRIMARY' AND seq_in_index=1 AND column_name='correction_id')
        OR (index_name='uk_marketing_resend_attempt' AND seq_in_index=1 AND column_name='attempt_id'))) = 2
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema='bk_marketing'
      AND referenced_table_schema='bk_marketing'
      AND ((table_name='marketing_publication_delivery_correction' AND constraint_name='fk_marketing_correction_attempt'
        AND column_name='attempt_id' AND referenced_table_name='marketing_publication_delivery_attempt' AND referenced_column_name='attempt_id')
        OR (table_name='marketing_publication_delivery_resend' AND constraint_name='fk_marketing_resend_attempt'
        AND column_name='attempt_id' AND referenced_table_name='marketing_publication_delivery_attempt' AND referenced_column_name='attempt_id')
        OR (table_name='marketing_publication_delivery_resend' AND constraint_name='fk_marketing_resend_correction'
        AND column_name='correction_id' AND referenced_table_name='marketing_publication_delivery_correction' AND referenced_column_name='correction_id'))) = 3
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_delivery_correction' AND constraint_type='CHECK' AND enforced='YES'
      AND constraint_name='ck_marketing_correction_terminal') = 1;
