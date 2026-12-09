SELECT IF(
    EXISTS (SELECT 1 FROM auth_permission WHERE permission_code='customer.temporary-buyer.appointment.source.own' AND active=1)
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261209_listing_temporary_appointment_auth'), 1, 0);
