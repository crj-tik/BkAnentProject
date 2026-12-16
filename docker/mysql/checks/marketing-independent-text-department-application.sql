SELECT ((SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
 AND table_name='marketing_independent_text_department_target' AND constraint_name IN ('PRIMARY',
 'uq_independent_text_department_target','chk_independent_text_department_target'))=3 AND
 (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
 AND table_name='marketing_independent_text_department_grant' AND constraint_name IN ('PRIMARY',
 'fk_independent_text_department_grant','chk_independent_text_department_grant'))=3 AND
 (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
 AND table_name='marketing_independent_text_department_application' AND constraint_name IN ('PRIMARY',
 'uq_independent_text_department_application_work','uq_independent_text_department_application_command',
 'fk_independent_text_department_application_work','fk_independent_text_department_application_review',
 'fk_independent_text_department_application_target','chk_independent_text_department_application'))=7);
