SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_image_upgrade' AND is_nullable='NO'
        AND (column_name IN ('image_uuid','image_revision','image_hash')
            OR (column_name='created_at' AND data_type='timestamp' AND datetime_precision=6
                AND LOWER(column_default)='current_timestamp(6)'))) = 4
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_plan_image_ref' AND is_nullable='NO'
        AND column_name IN ('task_id','image_uuid','image_revision','image_hash','content_id','content_revision',
            'content_hash','actor_user_id','department_id','platform','account_id','binding_version','plan_id',
            'plan_version','snapshot_hash')) = 15
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_image_notice' AND is_nullable='NO'
        AND ((column_name='notice_id' AND data_type='char' AND character_maximum_length=36)
            OR (column_name='recipient_user_id' AND data_type='bigint')
            OR (column_name='sent_at' AND data_type='timestamp' AND datetime_precision=6
                AND LOWER(column_default)='current_timestamp(6)'))) = 3
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_image_upgrade'
            AND index_name='PRIMARY') = 'image_uuid,image_revision'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_plan_image_ref'
            AND index_name='PRIMARY') = 'task_id,image_uuid'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_plan_image_ref'
            AND index_name='idx_marketing_plan_image_revision' AND non_unique=1) = 'image_uuid,image_revision'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='marketing_publication_image_notice'
            AND index_name='PRIMARY') = 'notice_id',
    1, 0);
