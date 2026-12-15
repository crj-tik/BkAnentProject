SELECT (
    (SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='marketing_handoff_listing_supplement_receipt')=18
    AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
     WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='marketing_handoff_listing_supplement_receipt'
       AND CONSTRAINT_NAME IN ('PRIMARY','chk_listing_supplement_distinct','chk_listing_supplement_kind','uq_listing_supplement_intent','uq_listing_supplement_item'))=5
);
