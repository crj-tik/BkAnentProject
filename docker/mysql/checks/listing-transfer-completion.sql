SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_transfer_completion')=15
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='listing_transfer_completion'
           AND constraint_name IN ('uq_listing_transfer_complete_signing','uq_listing_transfer_complete_request','fk_listing_transfer_complete_submission'))=3,
    1,0);
