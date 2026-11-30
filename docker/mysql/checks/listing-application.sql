SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_listing'
       AND table_name='listing_application' AND engine='InnoDB') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_application' AND column_name IN
       ('application_id','listing_id','type','submitted_version','delist_record_id','snapshot_version',
        'actor_user_id','request_id','request_hash','owner_customer_id','title','address','layout','area',
        'asking_price_yuan','submitted_at','status','active_listing_id')) = 18
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_application' AND column_name='request_id' AND collation_name='ascii_bin') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_application' AND column_name='active_listing_id' AND extra='STORED GENERATED'
       AND generation_expression LIKE '%status%' AND generation_expression LIKE '%PENDING%' AND generation_expression LIKE '%listing_id%') = 1
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_application' AND index_name='PRIMARY') = 'application_id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_application'
       AND index_name='uk_listing_application_request' AND non_unique=0) = 'actor_user_id,request_id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_application'
       AND index_name='uk_listing_application_pending' AND non_unique=0) = 'active_listing_id'
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema='bk_listing' AND table_name='listing_application'
       AND ((column_name='listing_id' AND referenced_table_name='listing_info' AND referenced_column_name='id')
         OR (column_name='delist_record_id' AND referenced_table_name='listing_delist_snapshot' AND referenced_column_name='delist_record_id'))) = 2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='bk_listing' AND table_name='listing_application'
       AND constraint_type='CHECK' AND constraint_name IN ('ck_listing_application_baseline','ck_listing_application_facts')) = 2;
