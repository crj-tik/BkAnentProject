SELECT
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_info' AND column_name='total_price' AND data_type='decimal'
       AND numeric_precision=16 AND numeric_scale=6 AND is_nullable='NO') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_info' AND column_name='asking_price_yuan' AND data_type='decimal'
       AND numeric_precision=16 AND numeric_scale=2) = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_info' AND column_name='description' AND data_type='varchar'
       AND character_maximum_length=4000 AND is_nullable='YES') = 1
    AND (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_listing'
       AND table_name='listing_correction_record' AND engine='InnoDB') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_correction_record') = 8
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_correction_record' AND column_name='id' AND data_type='char'
       AND character_maximum_length=36 AND character_set_name='ascii' AND collation_name='ascii_bin'
       AND is_nullable='NO') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_correction_record'
       AND column_name IN ('listing_id','operator_user_id','previous_version','resulting_version')
       AND data_type='bigint' AND column_type='bigint' AND is_nullable='NO') = 4
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_correction_record' AND column_name='changed_fields'
       AND data_type='json' AND is_nullable='NO') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_correction_record' AND column_name='occurred_at'
       AND data_type='timestamp' AND datetime_precision=6 AND is_nullable='NO') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing'
       AND table_name='listing_correction_record' AND column_name='index_event_id' AND data_type='varchar'
       AND character_maximum_length=64 AND character_set_name='ascii' AND collation_name='ascii_bin'
       AND is_nullable='NO') = 1
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_correction_record'
       AND index_name='PRIMARY' AND non_unique=0) = 'id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_correction_record'
       AND index_name='uk_listing_correction_version' AND non_unique=0) = 'listing_id,resulting_version'
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema='bk_listing'
       AND table_name='listing_correction_record' AND constraint_name='fk_listing_correction_listing'
       AND column_name='listing_id' AND referenced_table_schema='bk_listing'
       AND referenced_table_name='listing_info' AND referenced_column_name='id') = 1
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='bk_listing'
       AND table_name='listing_correction_record' AND constraint_type='CHECK' AND enforced='YES'
       AND constraint_name IN ('ck_listing_correction_version','ck_listing_correction_fields')) = 2;
