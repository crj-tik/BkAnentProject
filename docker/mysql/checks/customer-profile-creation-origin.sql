SELECT (COUNT(*)=3) FROM information_schema.table_constraints
WHERE table_schema=DATABASE() AND table_name='customer_profile_creation_origin'
 AND constraint_name IN ('PRIMARY','fk_customer_profile_creation_origin','chk_customer_profile_creation_origin');
