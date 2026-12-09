SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.referential_constraints WHERE constraint_schema='bk_listing'
        AND constraint_name='fk_listing_temp_appointment_listing')
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_listing'
        AND table_name='listing_temporary_viewing_appointment'
        AND index_name='uk_listing_temp_appointment_req' AND non_unique=0)=2,1,0);
