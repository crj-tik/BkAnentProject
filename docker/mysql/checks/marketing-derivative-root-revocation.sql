SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
         AND table_name='marketing_derivative_root_revocation' AND engine='InnoDB' AND table_collation='utf8mb4_bin')
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
         AND table_name='marketing_derivative_root_revocation'
         AND ((constraint_type='UNIQUE' AND constraint_name='uq_derivative_grant_revocation')
           OR (constraint_type='FOREIGN KEY' AND constraint_name='fk_derivative_revocation_grant')
           OR (constraint_type='CHECK' AND enforced='YES' AND constraint_name='ck_derivative_revocation_actor')))=3,
    1, 0);
