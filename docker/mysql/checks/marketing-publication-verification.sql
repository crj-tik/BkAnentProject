SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_delivery_verification' AND is_nullable='NO'
        AND column_name IN ('verification_id','attempt_id','attempt_version','previous_status','operator_user_id',
            'task_id','message_id','reason','external_publish_id','recorded_at')) = 10
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
        AND table_name='marketing_publication_delivery_verification' AND non_unique=0
        AND ((index_name='PRIMARY' AND column_name='verification_id')
          OR (index_name='uk_marketing_verification_attempt' AND column_name IN ('attempt_id','attempt_version'))
          OR (index_name='uk_marketing_verification_command' AND column_name IN ('task_id','message_id')))) = 5
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_publication_delivery_verification'
        AND constraint_name IN ('fk_marketing_verification_attempt','ck_marketing_verification_unknown')) = 2,
    1, 0);
