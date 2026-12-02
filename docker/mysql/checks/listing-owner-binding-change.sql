SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_listing'
       AND table_name='listing_owner_binding_change' AND engine='InnoDB') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_owner_binding_change'
       AND column_name IN ('id','actor_user_id','request_id','listing_id','delist_record_id','previous_owner_customer_id',
                           'owner_customer_id','listing_status','expected_version','resulting_version','decided_at')) = 11
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_owner_binding_change'
       AND index_name='uk_listing_owner_change_request' AND non_unique=0) = 'actor_user_id,request_id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_owner_binding_change'
       AND index_name='uk_listing_owner_change_version' AND non_unique=0) = 'listing_id,resulting_version'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_owner_binding_change'
       AND index_name='idx_listing_owner_change_cycle') = 'listing_id,delist_record_id,resulting_version'
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='bk_listing'
       AND table_name='listing_owner_binding_change' AND constraint_type='FOREIGN KEY'
       AND constraint_name IN ('fk_listing_owner_change_listing','fk_listing_owner_change_snapshot')) = 2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='bk_listing'
       AND table_name='listing_owner_binding_change' AND constraint_type='CHECK'
       AND constraint_name='ck_listing_owner_change_draft') = 1;
