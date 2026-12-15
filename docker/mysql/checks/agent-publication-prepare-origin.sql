SELECT (SELECT COUNT(*) FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='agent_supervised_publication_command'
          AND column_name IN ('prepare_company_id','prepare_department_id','prepare_actor_id',
                              'prepare_operation','prepare_outbound_hash') AND is_nullable='YES')=5
   AND EXISTS (SELECT 1 FROM information_schema.table_constraints
        WHERE constraint_schema=DATABASE() AND table_name='agent_supervised_publication_command'
          AND constraint_name='chk_agent_publication_prepare_origin' AND constraint_type='CHECK');
