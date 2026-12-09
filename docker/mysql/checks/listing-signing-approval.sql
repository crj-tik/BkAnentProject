SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_signing_approval')=14
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='listing_signing_approval'
           AND constraint_name IN ('uq_listing_signing_approval_req','uq_listing_signing_approval_sign','fk_listing_signing_approval_sign'))=3,
    1,0);
