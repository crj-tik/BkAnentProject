SELECT IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='marketing_handoff_move_case')=17 AND
    (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
    AND table_name='marketing_handoff_move_case' AND constraint_name IN
    ('uk_mhmc_case','uk_mhmc_assignment','fk_mhmc_assignment','fk_mhmc_duty','ck_mhmc_scope'))=5,1,0);
