SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_media' AND engine='InnoDB'
        AND table_name IN ('media_image_batch','media_image_batch_item','media_image_attempt','media_image_batch_successor'))=4
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_media'
        AND table_name='media_image_batch' AND column_name IN
            ('batch_id','bound_batch','request_json','permit_json','admitted_at_ms','result_json','claim_token'))=7
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_media' AND non_unique=0 AND (
        (table_name='media_image_batch' AND index_name='PRIMARY' AND column_name='batch_id' AND seq_in_index=1)
        OR (table_name='media_image_batch_item' AND (
            (index_name='PRIMARY' AND ((column_name='batch_id' AND seq_in_index=1) OR (column_name='item_index' AND seq_in_index=2)))
            OR (index_name='uk_media_item_id' AND column_name='item_id' AND seq_in_index=1)
            OR (index_name='uk_media_image_uuid' AND column_name='image_uuid' AND seq_in_index=1)))
        OR (table_name='media_image_attempt' AND index_name='PRIMARY' AND (
            (column_name='batch_id' AND seq_in_index=1) OR (column_name='item_index' AND seq_in_index=2)
            OR (column_name='attempt_number' AND seq_in_index=3)))
        OR (table_name='media_image_batch_successor' AND (
            (index_name='PRIMARY' AND ((column_name='source_batch_id' AND seq_in_index=1)
                OR (column_name='source_image_uuid' AND seq_in_index=2)))
            OR (index_name='uk_media_successor_batch' AND column_name='successor_batch_id' AND seq_in_index=1)))))=11
    AND (SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema='bk_media'
        AND constraint_name IN ('fk_media_item_batch','fk_media_attempt_item','fk_media_successor_source','fk_media_successor_batch'))=4
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema='bk_media'
        AND constraint_type='CHECK' AND constraint_name IN ('ck_media_attempt_number','ck_media_distinct_successor'))=2,
    1, 0);
