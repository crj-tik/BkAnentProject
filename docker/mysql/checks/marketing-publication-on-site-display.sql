SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_marketing'
      AND table_name IN ('marketing_publication_site_version','marketing_publication_site_head','marketing_publication_site_image')
      AND engine='InnoDB' AND table_collation='ascii_bin') = 3
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_marketing' AND (
      (table_name='marketing_publication_site_version' AND (
        (column_name='published_at' AND data_type='timestamp' AND datetime_precision=6 AND is_nullable='NO')
        OR (column_name='hidden_reason' AND character_maximum_length=16 AND is_nullable='YES')
        OR (column_name='display_mode' AND character_maximum_length=24 AND is_nullable='NO')))
      OR (table_name IN ('marketing_publication_site_version','marketing_publication_site_image') AND (
        (column_name='hidden_at' AND data_type='timestamp' AND datetime_precision=6 AND is_nullable='YES')
        OR (column_name='hide_evidence' AND character_maximum_length=36 AND is_nullable='YES')))
      OR (table_name='marketing_publication_site_head' AND (
        (column_name='display_revision' AND data_type='bigint' AND is_nullable='NO')
        OR (column_name='revision_token' AND character_maximum_length=36 AND is_nullable='NO'))))) = 9
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing' AND non_unique=0 AND (
      (table_name='marketing_publication_site_version' AND (
        (index_name='PRIMARY' AND seq_in_index=1 AND column_name='attempt_id')
        OR (index_name='uk_marketing_site_version_target' AND (
          (seq_in_index=1 AND column_name='account_id') OR (seq_in_index=2 AND column_name='target_id')
          OR (seq_in_index=3 AND column_name='attempt_id')))))
      OR (table_name='marketing_publication_site_head' AND index_name='PRIMARY' AND (
        (seq_in_index=1 AND column_name='account_id') OR (seq_in_index=2 AND column_name='target_id')))
      OR (table_name='marketing_publication_site_image' AND index_name='PRIMARY' AND (
        (seq_in_index=1 AND column_name='attempt_id') OR (seq_in_index=2 AND column_name='image_uuid'))))) = 8
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema='bk_marketing'
      AND referenced_table_schema='bk_marketing' AND column_name=referenced_column_name AND (
        (table_name='marketing_publication_site_head' AND constraint_name='fk_marketing_site_head_version'
          AND referenced_table_name='marketing_publication_site_version' AND (
            (ordinal_position=1 AND column_name='account_id') OR (ordinal_position=2 AND column_name='target_id')
            OR (ordinal_position=3 AND column_name='attempt_id')))
        OR (table_name='marketing_publication_site_version' AND constraint_name='fk_marketing_site_version_attempt'
          AND referenced_table_name='marketing_publication_delivery_attempt' AND column_name='attempt_id' AND ordinal_position=1)
        OR (table_name='marketing_publication_site_image' AND constraint_name='fk_marketing_site_image_version'
          AND referenced_table_name='marketing_publication_site_version' AND column_name='attempt_id' AND ordinal_position=1)
        OR (table_name='marketing_publication_site_image' AND constraint_name='fk_marketing_site_image_use'
          AND referenced_table_name='marketing_publication_delivery_use' AND (
            (ordinal_position=1 AND column_name='attempt_id') OR (ordinal_position=2 AND column_name='image_uuid'))))) = 7
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='bk_marketing'
      AND constraint_type='CHECK' AND enforced='YES' AND (
        (table_name='marketing_publication_site_version' AND constraint_name IN ('ck_marketing_site_version_mode','ck_marketing_site_version_hidden'))
        OR (table_name='marketing_publication_site_head' AND constraint_name='ck_marketing_site_head_revision')
        OR (table_name='marketing_publication_site_image' AND constraint_name='ck_marketing_site_image_hidden'))) = 4;
