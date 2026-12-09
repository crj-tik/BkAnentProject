SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
      AND table_name IN ('customer_identity_key_guard','customer_identity_attestation') AND engine='InnoDB')=2
    AND EXISTS (SELECT 1 FROM customer_identity_key_guard WHERE guard_id=1)
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
      AND table_name='customer_identity_attestation' AND index_name='uk_customer_identity_document' AND non_unique=0)=1,1,0);
