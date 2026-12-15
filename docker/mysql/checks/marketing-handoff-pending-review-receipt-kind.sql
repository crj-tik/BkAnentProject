SELECT (
    (SELECT COUNT(*) FROM information_schema.table_constraints
     WHERE table_schema=DATABASE() AND table_name='marketing_handoff_work_receipt'
       AND constraint_name='ck_mhwr_receipt_kind_v10' AND constraint_type='CHECK')=1
    AND (SELECT COUNT(*) FROM information_schema.check_constraints
     WHERE constraint_schema=DATABASE() AND constraint_name='ck_mhwr_receipt_kind_v10'
       AND check_clause LIKE '%PENDING_REVIEW%' AND check_clause LIKE '%EXTERNAL_RESULT%' AND check_clause LIKE '%WORKFLOW_DRAFT%' AND check_clause LIKE '%CASE_WAIT%')=1
);
