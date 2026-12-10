SELECT IF(
    EXISTS (SELECT 1 FROM auth_permission WHERE permission_code='listing.transfer.evidence.return' AND active=1)
    AND EXISTS (SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261210_listing_transfer_return_authorization'),1,0);
