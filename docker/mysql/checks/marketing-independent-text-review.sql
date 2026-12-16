SELECT ((SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
 AND table_name='marketing_independent_text_review' AND constraint_name IN ('PRIMARY','uq_independent_text_review_work',
 'uq_independent_text_submit_command','fk_independent_text_review_work','chk_independent_text_review'))=5 AND
 (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
 AND table_name='marketing_independent_text_review_decision' AND constraint_name IN ('PRIMARY','uq_independent_text_review_decision',
 'uq_independent_text_decision_command','fk_independent_text_review_decision','chk_independent_text_review_decision'))=5);
