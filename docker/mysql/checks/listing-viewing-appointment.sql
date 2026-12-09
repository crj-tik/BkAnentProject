SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_viewing_appointment')=12
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='listing_viewing_appointment'
           AND constraint_name IN ('uq_listing_viewing_appointment_req','fk_listing_viewing_appointment_listing'))=2,
    1,0);
