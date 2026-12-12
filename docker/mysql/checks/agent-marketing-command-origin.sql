SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
     AND table_name='agent_supervised_draft_command_origin')=8
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
         AND table_name='agent_supervised_draft_command_origin'
         AND constraint_name IN ('PRIMARY','fk_asdco_command','ck_asdco_evidence'))=3
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE constraint_schema=DATABASE()
         AND table_name='agent_supervised_draft_command_origin' AND constraint_name='fk_asdco_command'
         AND referenced_table_name='agent_supervised_draft_command'
         AND column_name=referenced_column_name AND column_name IN ('run_id','request_id'))=2,
    1,0);
