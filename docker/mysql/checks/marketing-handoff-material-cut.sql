SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_handoff_material_cut')=13
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_handoff_material_cut'
         AND constraint_name IN ('PRIMARY','ck_mhmc_versions','ck_mhmc_subject','ck_mhmc_items'))=4,
    1, 0);
