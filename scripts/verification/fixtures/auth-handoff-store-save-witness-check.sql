SELECT IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='auth_handoff_store_save_witness')=11 AND
    (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
    AND table_name='auth_handoff_store_save_witness' AND constraint_name IN ('PRIMARY','fk_ahssw_membership','ck_ahssw_scope'))=3,1,0);
