SELECT
    (SELECT COUNT(*) FROM bk_auth.auth_permission WHERE permission_code='listing.delist.admin'
       AND domain='listing' AND operation='delist.admin' AND active=1) = 1
    AND (SELECT COUNT(*) FROM bk_auth.auth_authorization_migration
       WHERE migration_id='20261203_listing_admin_delist_authorization') = 1;
