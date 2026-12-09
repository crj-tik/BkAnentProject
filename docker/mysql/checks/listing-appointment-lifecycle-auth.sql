SELECT IF(
    (SELECT COUNT(*) FROM auth_permission WHERE permission_code IN
        ('listing.viewing.appointment.read.own','listing.viewing.appointment.cancel.own') AND active=1)=2
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261209_listing_appointment_lifecycle_auth'), 1, 0);
