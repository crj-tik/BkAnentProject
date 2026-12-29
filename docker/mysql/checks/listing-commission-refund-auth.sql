-- 一次性迁移只创建退款五权，不建人工确认或主管退款权限。
SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE active=1 AND domain='listing' AND permission_code IN
 ('listing.commission.refund.read.own','listing.commission.refund.request.own','listing.commission.refund.register.own','listing.commission.refund.read.store','listing.commission.refund.review.store'))=5
 AND NOT EXISTS (SELECT 1 FROM auth_permission WHERE active=1 AND permission_code IN
 ('listing.commission.refund.confirm.store','listing.commission.refund.read.supervisor','listing.commission.refund.review.supervisor','listing.commission.refund.confirm.supervisor'))
 AND (SELECT COUNT(*) FROM auth_authorization_migration WHERE migration_id='20261229_listing_commission_refund_authorization')=1,
 1,0);
