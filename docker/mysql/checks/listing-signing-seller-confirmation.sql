SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name='listing_signing_seller_confirmation')
    AND (SELECT COUNT(*) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='listing_signing_seller_confirmation'
          AND index_name='uk_listing_sign_seller_request' AND non_unique=0
          AND ((seq_in_index=1 AND column_name='seller_user_id') OR (seq_in_index=2 AND column_name='request_id')))=2
    AND EXISTS (SELECT 1 FROM information_schema.key_column_usage
        WHERE table_schema=DATABASE() AND table_name='listing_signing_seller_confirmation'
          AND constraint_name='fk_listing_sign_seller_collab' AND column_name='collaboration_id'
          AND referenced_table_name='listing_signing_collaboration' AND referenced_column_name='collaboration_id'),1,0);
