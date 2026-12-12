SELECT IF(
    (SELECT COUNT(*) FROM information_schema.check_constraints
     WHERE constraint_schema=DATABASE() AND constraint_name='ck_mhwr_receipt_kind_v3'
       AND check_clause LIKE '%TRADE_DRAFT%' AND check_clause LIKE '%SITE_LOSS%'
       AND check_clause LIKE '%LISTING_MQ%' AND check_clause LIKE '%CASE_MQ%') = 1
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_handoff_work_receipt'
           AND constraint_name IN ('ck_mhwr_receipt_kind_v3','uq_mhwr_item','uq_mhwr_request','uq_mhwr_receipt','fk_mhwr_cut')) = 5,
    1, 0);
