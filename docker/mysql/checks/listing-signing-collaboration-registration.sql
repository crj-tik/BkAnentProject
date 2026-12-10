SELECT IF(
    (SELECT COUNT(*) FROM information_schema.key_column_usage
     WHERE table_schema=DATABASE() AND table_name='listing_signing_collaboration_registration'
       AND ((constraint_name='fk_sign_collab_registration_ref' AND column_name='collaboration_id'
          AND referenced_table_name='listing_signing_collaboration' AND referenced_column_name='collaboration_id')
       OR (constraint_name='fk_sign_collab_registration_deal' AND column_name='signing_id'
          AND referenced_table_name='listing_signing_registration' AND referenced_column_name='signing_id')))=2
    AND EXISTS (SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='listing_signing_collaboration_registration'
       AND index_name='uk_sign_collab_registration_deal' AND non_unique=0 AND column_name='signing_id'),1,0);
