SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_inquiry'
    AND column_name IN ('inquiry_id','initial_state','attribution_state','person_id','project_key','address_guard_key',
     'source_profile_id','source_revision','attestation_id','actor_user_id','broker_id','company_id','attributed_store',
     'listing_id','listing_version','command_hash','initial_project_proof','final_listing_version','final_project_proof','effective_ms'))=20
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_relationship'
    AND column_name IN ('person_id','project_key','address_guard_key','first_inquiry_id','first_source_profile_id',
     'first_source_revision','first_attestation_id','first_actor','first_broker','first_company','first_store',
     'first_listing_id','first_listing_version','first_project_proof','first_effective_ms') AND is_nullable='NO')=15
 AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
   WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_relationship' AND index_name='PRIMARY')='person_id,project_key'
 AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
   WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_relationship' AND index_name='uk_buyer_project_address' AND non_unique=0)='person_id,address_guard_key'
 AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
   WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_relationship' AND index_name='uk_buyer_project_first_inquiry' AND non_unique=0)='first_inquiry_id',1,0);
