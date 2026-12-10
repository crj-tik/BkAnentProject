SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.key_column_usage
     WHERE table_schema=DATABASE() AND table_name='listing_signing_collaboration_correction_confirm'
       AND constraint_name='fk_sign_collab_corr_confirm_proposal' AND column_name='proposal_id'
       AND referenced_table_name='listing_signing_collaboration_correction' AND referenced_column_name='proposal_id')
    AND (SELECT COUNT(*) FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='listing_signing_collaboration_correction_confirm' AND non_unique=0
       AND ((index_name='PRIMARY' AND ((seq_in_index=1 AND column_name='proposal_id') OR (seq_in_index=2 AND column_name='side')))
        OR (index_name='uk_sign_collab_corr_confirm_req' AND
            ((seq_in_index=1 AND column_name='actor_user_id') OR (seq_in_index=2 AND column_name='request_id')))))=4,1,0);
