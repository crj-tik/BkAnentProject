SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables
        WHERE table_schema=DATABASE() AND table_name='listing_signing_collaboration')
    AND (SELECT COUNT(*) FROM information_schema.statistics
         WHERE table_schema=DATABASE() AND table_name='listing_signing_collaboration'
           AND index_name='uk_listing_sign_collab_request' AND non_unique=0
           AND ((seq_in_index=1 AND column_name='seller_user_id') OR (seq_in_index=2 AND column_name='request_id')))=2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE table_schema=DATABASE() AND table_name='listing_signing_collaboration'
           AND constraint_name IN ('ck_listing_sign_collab_version','ck_listing_sign_collab_parties','ck_listing_sign_collab_expiry')
           AND enforced='YES')=3,1,0);
