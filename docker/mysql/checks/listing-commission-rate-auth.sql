-- 一次性迁移只创建费率四权，不把经理和经纪的独立授权合并。
SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE active=1 AND domain='listing' AND permission_code IN
 ('listing.commission.rate.read.own','listing.commission.rate.request.own','listing.commission.rate.read.store','listing.commission.rate.review.store'))=4
 AND (SELECT COUNT(*) FROM auth_authorization_migration WHERE migration_id='20261228_listing_commission_rate_authorization')=1,
 1,0);
