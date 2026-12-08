SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_marketing'
      AND table_name IN ('marketing_department_channel','marketing_department_channel_grant','marketing_publication_right')) = 3
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
      AND table_name='marketing_department_channel' AND index_name='uk_marketing_department_endpoint'
      AND column_name='endpoint_key' AND non_unique=0) = 1;
