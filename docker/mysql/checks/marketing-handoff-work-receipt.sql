SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_handoff_work_receipt')=18
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_handoff_work_receipt'
         AND constraint_name IN ('PRIMARY','uq_mhwr_item','uq_mhwr_request','uq_mhwr_receipt',
             'fk_mhwr_cut','ck_mhwr_kind','ck_mhwr_period','ck_mhwr_pairs','ck_mhwr_actor'))=9,
    1, 0);
