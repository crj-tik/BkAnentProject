SELECT (
    (SELECT COUNT(*) FROM information_schema.table_constraints
      WHERE table_schema=DATABASE() AND table_name='marketing_handoff_prepare_supplement_receipt'
        AND constraint_name IN ('uq_prepare_supplement_intent','uq_prepare_supplement_item','chk_prepare_supplement_distinct'))=3
    AND EXISTS (SELECT 1 FROM information_schema.check_constraints
      WHERE constraint_schema=DATABASE() AND check_clause LIKE '%PREPARE_WAIT%')
);
