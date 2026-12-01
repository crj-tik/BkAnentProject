SELECT
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing' AND table_name='listing_application'
       AND column_name IN ('submitted_owner_user_id','submitted_broker_id','binding_recorded')) = 3
    AND (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_listing'
       AND table_name='listing_application_review' AND engine='InnoDB') = 1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing' AND table_name='listing_application_review'
       AND column_name IN ('review_id','application_id','listing_id','reviewer_user_id','request_id','request_hash',
         'reviewed_submitted_version','decision','reason','decided_at','application_status','listing_status',
         'resulting_version','status_record_id','index_event_id')) = 15
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_application_review'
       AND index_name='uk_listing_review_application' AND non_unique=0) = 'application_id'
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
       WHERE table_schema='bk_listing' AND table_name='listing_application_review'
       AND index_name='uk_listing_review_request' AND non_unique=0) = 'reviewer_user_id,request_id'
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='bk_listing'
       AND table_name='listing_application_review' AND constraint_type='CHECK' AND constraint_name='ck_listing_review_decision') = 1;
