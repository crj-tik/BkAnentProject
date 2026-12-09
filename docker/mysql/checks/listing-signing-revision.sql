SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_signing_revision')=19
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='listing_signing_revision'
           AND constraint_name IN ('PRIMARY','uq_listing_sign_revision_request','fk_listing_sign_revision_registration'))=3,
    1, 0);
