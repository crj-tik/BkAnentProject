SELECT IF(
    EXISTS (SELECT 1 FROM auth_permission WHERE permission_code='listing.signing.review.approve' AND domain='listing' AND active=1)
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261209_listing_signing_approval_authorization'),1,0);
