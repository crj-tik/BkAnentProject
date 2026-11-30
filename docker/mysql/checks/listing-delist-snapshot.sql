SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_listing'
       AND table_name='listing_delist_snapshot' AND engine='InnoDB') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_delist_snapshot' AND column_name IN
       ('delist_record_id','listing_id','listing_version','owner_customer_id','title','address','layout','area','asking_price_yuan')) = 9
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_delist_snapshot' AND data_type='decimal' AND numeric_scale=2
       AND ((column_name='area' AND numeric_precision=10) OR (column_name='asking_price_yuan' AND numeric_precision=16))) = 2
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_delist_snapshot'
       AND index_name='PRIMARY') = 'delist_record_id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_delist_snapshot'
       AND index_name='uk_listing_delist_version' AND non_unique=0) = 'listing_id,listing_version'
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema='bk_listing'
       AND table_name='listing_delist_snapshot' AND column_name='delist_record_id'
       AND referenced_table_schema='bk_listing' AND referenced_table_name='listing_status_record'
       AND referenced_column_name='id') = 1;
