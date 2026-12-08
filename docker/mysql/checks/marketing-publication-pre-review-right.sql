SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_pre_review_right'
        AND engine='InnoDB' AND table_collation='ascii_bin')
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_pre_review_right' AND is_nullable='NO'
        AND ((column_name IN ('right_id','image_uuid') AND data_type='varchar' AND character_maximum_length=36)
            OR (column_name IN ('content_id','purpose') AND data_type='varchar' AND character_maximum_length=40)
            OR (column_name IN ('working_hash','image_hash') AND data_type='char' AND character_maximum_length=64)
            OR (column_name='evidence_ref' AND data_type='varchar' AND character_maximum_length=128)
            OR (column_name IN ('account_id','binding_version','working_revision','owner_user_id','image_version',
                'approved_by') AND data_type='bigint')
            OR (column_name='approved_at' AND data_type='timestamp' AND datetime_precision=6
                AND LOWER(column_default)='current_timestamp(6)'))) = 14
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_pre_review_right' AND is_nullable='YES'
        AND ((column_name='revoked_by' AND data_type='bigint')
            OR (column_name='revoked_at' AND data_type='timestamp' AND datetime_precision=6))) = 2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_publication_pre_review_right' AND constraint_type='CHECK' AND enforced='YES'
        AND constraint_name IN ('ck_publication_pre_review_scope','ck_publication_pre_review_revocation')) = 2
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_pre_review_right'
            AND index_name='PRIMARY') = 'right_id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_pre_review_right'
            AND index_name='idx_publication_pre_review_right' AND non_unique=1)
        = 'account_id,binding_version,content_id,working_revision,image_uuid',
    1, 0);
