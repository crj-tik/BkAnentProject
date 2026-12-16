SELECT (COUNT(*)=3) FROM information_schema.table_constraints
WHERE table_schema=DATABASE() AND table_name='marketing_independent_text_draft'
  AND constraint_name IN ('PRIMARY','uq_marketing_independent_text_command','chk_marketing_independent_text_draft');
