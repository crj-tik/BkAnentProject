SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_transfer_termination')=12
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='listing_transfer_termination' AND constraint_name IN
            ('uq_listing_transfer_termination_signing','uq_listing_transfer_termination_req','fk_listing_transfer_termination_approval'))=3,
    1, 0);
