SELECT IF(EXISTS (SELECT 1 FROM auth_permission WHERE active=1 AND
    permission_code='listing.signing.collaboration.buyer.confirm.own')
    AND EXISTS (SELECT 1 FROM auth_authorization_migration
        WHERE migration_id='20261210_listing_signing_buyer_confirmation_authorization'),1,0);
