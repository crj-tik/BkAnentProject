SELECT IF(
    EXISTS (SELECT 1 FROM auth_permission WHERE permission_code='listing.viewing.appointment.write.own' AND domain='listing' AND active=1)
    AND EXISTS (SELECT 1 FROM auth_permission WHERE permission_code='customer.viewing.appointment.source.own' AND domain='customer' AND active=1)
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261209_listing_viewing_appointment_authorization'),1,0);
