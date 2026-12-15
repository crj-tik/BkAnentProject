SELECT (COUNT(*)=3) FROM information_schema.table_constraints
WHERE table_schema=DATABASE() AND table_name='customer_inquiry_verification_origin'
  AND constraint_name IN ('PRIMARY','fk_customer_inquiry_verification_origin','chk_customer_inquiry_verification_origin');
