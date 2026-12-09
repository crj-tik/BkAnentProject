SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_transfer_submission')=16
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='listing_transfer_submission'
           AND constraint_name IN ('uq_listing_transfer_submission_req','uq_listing_transfer_submission_rev','fk_listing_transfer_submission_approval'))=3,
    1,0);
