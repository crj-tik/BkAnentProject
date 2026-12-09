SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name IN ('marketing_derivative_notice_checkpoint','marketing_derivative_notice_pending')
        AND engine='InnoDB' AND table_collation='utf8mb4_bin') = 2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name IN ('marketing_derivative_notice_checkpoint','marketing_derivative_notice_pending')
        AND (constraint_type='PRIMARY KEY' OR (constraint_type='FOREIGN KEY'
            AND constraint_name IN ('fk_deriv_notice_scan_revocation','fk_deriv_notice_publication','fk_deriv_notice_revocation'))
            OR (constraint_type='CHECK' AND enforced='YES' AND constraint_name='ck_deriv_notice_creator'))) = 6,
    1, 0);
