SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name='marketing_root_derivative_publication' AND engine='InnoDB' AND table_collation='utf8mb4_bin')
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_root_derivative_publication'
        AND ((constraint_type='UNIQUE' AND constraint_name='uq_root_derivative_first_publication')
          OR (constraint_type='FOREIGN KEY' AND constraint_name='fk_root_derivative_publication_draft')
          OR (constraint_type='CHECK' AND enforced='YES' AND constraint_name='ck_root_derivative_publication_snapshot')))=3,
    1, 0);
