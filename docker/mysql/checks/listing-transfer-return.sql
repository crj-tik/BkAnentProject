SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_transfer_return')=10
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='listing_transfer_return' AND constraint_name IN
            ('uq_listing_transfer_return_sub','uq_listing_transfer_return_req','fk_listing_transfer_return_submission'))=3,
    1, 0);
