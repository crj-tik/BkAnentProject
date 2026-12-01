SELECT
    (SELECT COUNT(*) FROM bk_auth.auth_permission WHERE permission_code='listing.application.review'
       AND domain='listing' AND operation='application.review' AND active=1) = 1
    AND (SELECT COUNT(*) FROM bk_auth.auth_authorization_migration
       WHERE migration_id='20261201_listing_application_review_authorization') = 1;
