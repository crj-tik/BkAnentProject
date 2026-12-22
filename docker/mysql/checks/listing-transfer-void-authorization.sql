SELECT IF(
    (SELECT COUNT(*) FROM auth_permission WHERE active=1 AND permission_code IN
        ('listing.transfer.void.initiate','listing.transfer.void.confirm'))=2
    AND EXISTS (SELECT 1 FROM auth_authorization_migration
        WHERE migration_id='20261223_listing_transfer_void_authorization'),1,0);
