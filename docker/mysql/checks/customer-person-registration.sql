SELECT
 (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='bk_customer'
 AND TABLE_NAME IN ('customer_person','customer_person_source','customer_person_identity','customer_person_registration_receipt') AND ENGINE='InnoDB')=4
 AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='bk_customer' AND TABLE_NAME='customer_person_source'
 AND INDEX_NAME='PRIMARY' AND COLUMN_NAME='profile_id' AND NON_UNIQUE=0)=1
 AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='bk_customer' AND TABLE_NAME='customer_person_identity'
 AND COLUMN_NAME='canonical_profile_id' AND NON_UNIQUE=0)=1
 AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='bk_customer' AND TABLE_NAME='customer_person_registration_receipt'
 AND INDEX_NAME='PRIMARY' AND NON_UNIQUE=0 AND ((SEQ_IN_INDEX=1 AND COLUMN_NAME='actor_user_id') OR (SEQ_IN_INDEX=2 AND COLUMN_NAME='request_id')))=2
 AND NOT EXISTS(SELECT 1 FROM bk_customer.customer_person_source s JOIN bk_customer.customer_person p ON p.person_id=s.provisional_person_id WHERE p.anchor_profile_id<>s.profile_id)
 AND NOT EXISTS(SELECT 1 FROM bk_customer.customer_person_source s WHERE s.person_id<>s.provisional_person_id
 AND NOT EXISTS(SELECT 1 FROM bk_customer.customer_person_identity i WHERE i.person_id=s.person_id))
 AND NOT EXISTS(SELECT 1 FROM bk_customer.customer_person_identity i JOIN bk_customer.customer_person p ON p.person_id=i.person_id
 WHERE p.anchor_profile_id<>i.canonical_profile_id)
 AND NOT EXISTS(SELECT 1 FROM bk_customer.customer_person_registration_receipt r WHERE r.result_state IS NULL OR r.recorded_ms IS NULL);
