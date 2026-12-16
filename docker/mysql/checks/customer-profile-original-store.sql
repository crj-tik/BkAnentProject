SELECT IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='customer_profile_original_store')=10 AND
    (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
    AND table_name='customer_profile_original_store' AND constraint_name IN
    ('uq_customer_profile_store_ingress','fk_customer_profile_original_store','ck_customer_profile_original_store'))=3,1,0);
