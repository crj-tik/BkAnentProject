SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name='marketing_root_derivative_draft' AND engine='InnoDB' AND table_collation='utf8mb4_bin')
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_root_derivative_draft'
        AND ((constraint_type='UNIQUE' AND constraint_name='uq_root_derivative_creator_request')
          OR (constraint_type='FOREIGN KEY' AND constraint_name='fk_root_derivative_draft_grant')
          OR (constraint_type='CHECK' AND enforced='YES' AND constraint_name='ck_root_derivative_draft_fields')))=3,
    1, 0);
