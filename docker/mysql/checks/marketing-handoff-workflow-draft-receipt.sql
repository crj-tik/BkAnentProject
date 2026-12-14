SELECT
    (SELECT COUNT(*) FROM information_schema.check_constraints
     WHERE constraint_schema=DATABASE() AND constraint_name='ck_mhwr_receipt_kind_v8'
       AND check_clause LIKE '%CASE_WAIT%' AND check_clause LIKE '%mgd-%'
       AND check_clause LIKE '%LISTING_WAIT%' AND check_clause LIKE '%QUEUE_LOSS%'
       AND check_clause LIKE '%WORKFLOW_DRAFT%' AND check_clause LIKE '%mwd-%') = 1
    AND
    (SELECT COUNT(*) FROM information_schema.table_constraints
     WHERE constraint_schema=DATABASE() AND table_name='marketing_handoff_work_receipt'
       AND constraint_type='UNIQUE' AND constraint_name IN ('uq_mhwr_item','uq_mhwr_request','uq_mhwr_receipt')) = 3 AS migration_ok;
