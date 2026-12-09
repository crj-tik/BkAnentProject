SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_signing_cancellation')=11
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='listing_signing_cancellation'
           AND constraint_name IN ('uq_listing_sign_cancel_request','uq_listing_sign_cancel_registration','fk_listing_sign_cancel_registration'))=3,
    1, 0);
