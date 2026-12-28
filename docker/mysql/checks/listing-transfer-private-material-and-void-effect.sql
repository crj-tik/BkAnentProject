SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name IN ('listing_transfer_attachment','listing_transfer_attachment_chunk','listing_transfer_submission_attachment','listing_transfer_void_reason','listing_transfer_void_effect','listing_transfer_action_authority'))=6
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_transfer_attachment_chunk' AND column_name='content' AND data_type='mediumblob')=1
    AND (SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema=DATABASE()
        AND constraint_name IN ('fk_transfer_attachment_signing','fk_transfer_chunk_attachment','fk_transfer_manifest_submission','fk_transfer_manifest_attachment','fk_transfer_void_reason_proposal','fk_transfer_void_effect_confirmation','fk_transfer_void_effect_completion','fk_transfer_action_signing'))=8,1,0);
