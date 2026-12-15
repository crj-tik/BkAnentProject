SELECT (COUNT(*)=4) FROM information_schema.table_constraints
WHERE table_schema=DATABASE() AND table_name='customer_inquiry_verification_receipt'
 AND constraint_name IN ('PRIMARY','uq_customer_inquiry_verification_generation','fk_customer_inquiry_verification_receipt','chk_customer_inquiry_verification_receipt');
