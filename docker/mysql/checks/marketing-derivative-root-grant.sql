SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
         AND table_name IN ('marketing_derivative_application','marketing_derivative_decision','marketing_derivative_root_grant')
         AND engine='InnoDB' AND table_collation='utf8mb4_bin')=3
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
         AND constraint_type='UNIQUE' AND constraint_name IN ('uq_derivative_requester_request','uq_derivative_reapplication',
          'uq_derivative_application_decision','uq_derivative_grant_decision'))=4
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
         AND constraint_type='FOREIGN KEY' AND constraint_name IN ('fk_derivative_decision_application','fk_derivative_grant_decision'))=2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
         AND constraint_type='CHECK' AND enforced='YES'
         AND constraint_name IN ('ck_derivative_source_scope','ck_derivative_decision_outcome'))=2,
    1, 0);
