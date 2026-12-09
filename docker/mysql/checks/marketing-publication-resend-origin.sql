SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_resend_origin' AND engine='InnoDB' AND table_collation='ascii_bin')
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_resend_origin' AND
        ((constraint_name='PRIMARY' AND column_name='task_id')
        OR (constraint_name='fk_marketing_resend_origin_task' AND column_name='task_id'
            AND referenced_table_name='marketing_publication_workflow' AND referenced_column_name='task_id')
        OR (constraint_name='fk_marketing_resend_origin_review' AND column_name='correction_id'
            AND referenced_table_name='marketing_publication_delivery_correction' AND referenced_column_name='correction_id'))) = 3,
    1, 0);
