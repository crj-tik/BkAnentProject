SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_marketing'
      AND table_name IN ('marketing_publication_workflow','marketing_publication_workflow_receipt')) = 2
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
      AND table_name='marketing_publication_workflow' AND index_name='uk_marketing_publication_run'
      AND column_name IN ('actor_user_id','run_id') AND non_unique=0) = 2;
