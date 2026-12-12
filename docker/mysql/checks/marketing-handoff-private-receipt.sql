SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_handoff_private_receipt')=17
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_handoff_private_receipt'
         AND constraint_name IN ('PRIMARY','uq_mhpr_item','uq_mhpr_request','uq_mhpr_receipt',
             'fk_mhpr_cut','ck_mhpr_period','ck_mhpr_pairs','ck_mhpr_actor'))=8,
    1, 0);
