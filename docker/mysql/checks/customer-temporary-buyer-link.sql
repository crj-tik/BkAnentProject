SELECT IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_customer'
    AND table_name IN ('customer_temporary_buyer_link','customer_temporary_buyer_link_receipt'))=2
  AND (SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema='bk_customer'
    AND constraint_name IN ('fk_temp_buyer_link_formal','fk_temp_buyer_link_owner','fk_temp_buyer_link_receipt'))=3,1,0);
