SELECT
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_marketing'
        AND table_name='marketing_campaign_manual_review') = 1
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
        AND table_name='marketing_campaign_manual_review' AND index_name='uk_campaign_manual_review_attempt'
        AND column_name='attempt_id' AND non_unique=0) = 1
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
        AND table_name='marketing_campaign_manual_review' AND index_name='uk_campaign_manual_review_operation'
        AND column_name IN ('operator_user_id','request_id') AND non_unique=0) = 2
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
        AND table_name='marketing_campaign_manual_resend' AND index_name='uk_campaign_resend_previous'
        AND column_name='previous_attempt_id' AND non_unique=0) = 1;
