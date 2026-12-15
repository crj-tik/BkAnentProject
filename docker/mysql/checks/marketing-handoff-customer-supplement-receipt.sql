SELECT (
    (SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='marketing_handoff_customer_supplement_receipt')=17
    AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
     WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='marketing_handoff_customer_supplement_receipt'
       AND CONSTRAINT_NAME IN ('PRIMARY','chk_customer_supplement_distinct','uq_customer_supplement_intent','uq_customer_supplement_item'))=4
);
