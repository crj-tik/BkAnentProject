SELECT ((SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
 AND table_name='marketing_independent_text_department_enqueue' AND constraint_name IN ('PRIMARY',
 'uq_independent_text_enqueue_attempt','uq_independent_text_enqueue_command','fk_independent_text_enqueue_application',
 'chk_independent_text_enqueue_scope','chk_independent_text_enqueue_state'))=6);
