SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_right_loss' AND engine='InnoDB' AND table_collation='ascii_bin') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_right_loss' AND (
        (column_name IN ('loss_instant','deadline') AND data_type='timestamp' AND datetime_precision=6 AND is_nullable='NO')
        OR (column_name='disposed_at' AND data_type='timestamp' AND datetime_precision=6 AND is_nullable='YES')
        OR (column_name IN ('loss_id','attempt_id','image_uuid','loss_right_id','status') AND is_nullable='NO')
        OR (column_name='disposition_evidence' AND character_maximum_length=128 AND is_nullable='YES'))) = 9
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_right_loss' AND (
        (non_unique=0 AND index_name='PRIMARY' AND seq_in_index=1 AND column_name='loss_id')
        OR (non_unique=0 AND index_name='uk_marketing_right_loss_episode' AND (
          (seq_in_index=1 AND column_name='attempt_id') OR (seq_in_index=2 AND column_name='image_uuid')
          OR (seq_in_index=3 AND column_name='loss_instant')))
        OR (non_unique=1 AND index_name='idx_marketing_right_loss_due' AND (
          (seq_in_index=1 AND column_name='status') OR (seq_in_index=2 AND column_name='deadline')
          OR (seq_in_index=3 AND column_name='loss_id'))))) = 7
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_right_loss' AND non_unique=0
      AND index_name IN ('PRIMARY','uk_marketing_right_loss_episode')) = 4
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_right_loss' AND constraint_name='fk_marketing_right_loss_use'
      AND referenced_table_schema='bk_marketing' AND referenced_table_name='marketing_publication_delivery_use'
      AND column_name=referenced_column_name AND ((ordinal_position=1 AND column_name='attempt_id')
        OR (ordinal_position=2 AND column_name='image_uuid'))) = 2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_right_loss' AND constraint_type='CHECK' AND enforced='YES'
      AND constraint_name IN ('ck_marketing_right_loss_disposition','ck_marketing_right_loss_deadline')) = 2;
