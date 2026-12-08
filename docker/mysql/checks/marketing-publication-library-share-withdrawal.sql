SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_library_share_withdrawal'
        AND engine='InnoDB' AND table_collation='ascii_bin')
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_library_share_withdrawal' AND is_nullable='NO'
        AND ((column_name IN ('withdrawal_id','image_uuid') AND data_type='char' AND character_maximum_length=36)
            OR (column_name IN ('withdrawn_by','previous_scope_id') AND data_type='bigint')
            OR (column_name='previous_scope' AND data_type='varchar' AND character_maximum_length=16)
            OR (column_name='withdrawn_at' AND data_type='timestamp' AND datetime_precision=6
                AND LOWER(column_default)='current_timestamp(6)'))) = 6
    AND EXISTS (SELECT 1 FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_publication_library_share_withdrawal' AND constraint_type='CHECK'
        AND constraint_name='ck_library_share_withdrawal_scope' AND enforced='YES')
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_library_share_withdrawal'
            AND index_name='PRIMARY') = 'withdrawal_id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_library_share_withdrawal'
            AND index_name='idx_library_share_withdrawal_image' AND non_unique=1) = 'image_uuid,withdrawn_at',
    1, 0);
