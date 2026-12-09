SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.referential_constraints WHERE constraint_schema='bk_listing'
        AND constraint_name='fk_appointment_cancel_listing')
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_listing'
        AND table_name='listing_viewing_appointment_cancellation'
        AND index_name IN ('uk_appointment_cancel_request','uk_appointment_cancel_target') AND non_unique=0)=4,1,0);
