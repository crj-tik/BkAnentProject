SELECT IF(EXISTS (SELECT 1 FROM auth_permission WHERE active=1 AND
    permission_code='listing.signing.collaboration.registration.check.own')
    AND EXISTS (SELECT 1 FROM auth_authorization_migration
        WHERE migration_id='20261210_signing_registration_qual_auth'),1,0);
