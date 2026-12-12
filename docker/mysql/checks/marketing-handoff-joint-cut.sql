SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_handoff_joint_cut')=7
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_handoff_joint_cut'
         AND constraint_name IN ('PRIMARY','ck_mhjc_scope','ck_mhjc_payload'))=3,
    1, 0);
