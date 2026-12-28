SELECT IF((SELECT COUNT(*) FROM information_schema.check_constraints
 WHERE constraint_schema=DATABASE() AND constraint_name IN
 ('ck_formal_viewing_time_basis','ck_temp_viewing_count','ck_view_lifecycle_class')
 AND check_clause LIKE '%RELISTED_GAP_VIEWING%')=3,1,0);
