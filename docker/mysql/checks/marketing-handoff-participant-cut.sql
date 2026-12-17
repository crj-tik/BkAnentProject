SELECT IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='marketing_handoff_participant_cut')=18 AND
    (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
    AND table_name='marketing_handoff_participant_cut' AND constraint_name IN
    ('fk_mhpc_joint_cut','ck_mhpc_scope','ck_mhpc_projection'))=3,1,0);
