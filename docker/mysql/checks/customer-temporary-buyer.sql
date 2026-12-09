SELECT IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_customer'
    AND table_name IN ('customer_temporary_buyer_key_guard','customer_temporary_buyer_person',
                       'customer_temporary_buyer_owner','customer_temporary_buyer_receipt'))=4
  AND (SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema='bk_customer'
    AND constraint_name IN ('fk_temp_buyer_person','fk_temp_buyer_receipt_owner'))=2
  AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_customer'
    AND table_name='customer_temporary_buyer_owner' AND index_name='uk_temp_buyer_owner' AND non_unique=0)=2,
  1,0);
