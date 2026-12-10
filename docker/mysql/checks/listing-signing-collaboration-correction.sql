SELECT IF(
    (SELECT COUNT(*) FROM information_schema.key_column_usage
     WHERE table_schema=DATABASE() AND table_name='listing_signing_collaboration_correction'
       AND ((constraint_name='fk_sign_collab_correction_deal' AND column_name='signing_id'
          AND referenced_table_name='listing_signing_collaboration_registration' AND referenced_column_name='signing_id')
       OR (constraint_name='fk_sign_collab_correction_return' AND referenced_table_name='listing_signing_revision'
         AND ((column_name='signing_id' AND referenced_column_name='signing_id')
           OR (column_name='base_registration_revision' AND referenced_column_name='revision_after')))))=3
    AND (SELECT COUNT(*) FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='listing_signing_collaboration_correction' AND non_unique=0
       AND ((index_name='uk_sign_collab_correction_version' AND
             ((seq_in_index=1 AND column_name='signing_id') OR (seq_in_index=2 AND column_name='base_registration_revision')
               OR (seq_in_index=3 AND column_name='proposal_version')))
        OR (index_name='uk_sign_collab_correction_request' AND
             ((seq_in_index=1 AND column_name='actor_user_id') OR (seq_in_index=2 AND column_name='request_id')))))=5,1,0);
