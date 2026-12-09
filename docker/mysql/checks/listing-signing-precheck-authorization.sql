SELECT IF(
    EXISTS (SELECT 1 FROM auth_permission WHERE permission_code='listing.signing.precheck.own' AND domain='listing' AND active=1)
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261209_listing_signing_precheck_authorization'),1,0);
