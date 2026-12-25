SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_info'
  AND column_name IN ('project_name','project_address','building_no','unit_no','room_no','physical_identity_key','physical_address_guard_key','physical_identity_origin','seller_first_actor','seller_first_broker','seller_first_company','seller_first_store','seller_first_owner_source_id','seller_first_attestation_ref','seller_first_source_revision','seller_first_bound_ms','seller_first_command_hash') AND is_nullable='YES')=17
 AND EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_info'
   AND index_name='uk_listing_physical_identity' AND column_name='physical_identity_key' AND non_unique=0)
 AND EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_info'
   AND index_name='uk_listing_physical_address_guard' AND column_name='physical_address_guard_key' AND non_unique=0)
 AND NOT EXISTS(SELECT 1 FROM listing_info WHERE (physical_identity_key IS NULL)<>(physical_address_guard_key IS NULL))
 AND NOT EXISTS(SELECT 1 FROM listing_info WHERE seller_first_actor IS NOT NULL AND (physical_identity_key IS NULL
   OR seller_first_broker IS NULL OR seller_first_company IS NULL OR seller_first_store IS NULL OR seller_first_owner_source_id IS NULL
   OR seller_first_attestation_ref IS NULL OR seller_first_source_revision IS NULL OR seller_first_source_revision<0 OR seller_first_bound_ms IS NULL OR seller_first_command_hash IS NULL)),1,0);
