SELECT IF((SELECT COUNT(*) FROM auth_permission WHERE active=1 AND permission_code IN
    ('listing.signing.collaboration.invite.own', 'listing.signing.collaboration.receive.own'))=2
    AND EXISTS (SELECT 1 FROM auth_authorization_migration
        WHERE migration_id='20261210_listing_signing_collaboration_authorization'),1,0);
