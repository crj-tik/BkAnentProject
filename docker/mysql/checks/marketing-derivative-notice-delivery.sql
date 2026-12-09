SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name='marketing_derivative_notice_delivery' AND engine='InnoDB' AND table_collation='utf8mb4_bin')
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_derivative_notice_delivery'
        AND (constraint_type='PRIMARY KEY' OR (constraint_type='FOREIGN KEY' AND constraint_name='fk_deriv_notice_delivery_pending')
            OR (constraint_type='CHECK' AND enforced='YES' AND constraint_name='ck_deriv_notice_delivery_ack'))) = 3,
    1, 0);
