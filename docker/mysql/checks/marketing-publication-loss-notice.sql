SELECT (SELECT COUNT(*) FROM information_schema.tables
        WHERE table_schema='bk_marketing' AND table_name IN ('marketing_publication_loss_scan','marketing_publication_loss_notice'))=2
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_marketing'
        AND table_name='marketing_publication_loss_notice' AND index_name='PRIMARY'
        AND column_name IN ('loss_id','recipient_user_id'))=2;
