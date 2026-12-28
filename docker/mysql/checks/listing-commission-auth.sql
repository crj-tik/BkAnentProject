SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE domain='listing' AND active=1 AND permission_code IN
 ('listing.commission.read.own','listing.commission.confirm.own','listing.commission.issue.own','listing.commission.issue.review.store'))=4
 AND EXISTS(SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_listing_commission_authorization'),1,0);
