SELECT IF(
 (SELECT COUNT(*) FROM auth_permission WHERE domain='business' AND active=1 AND permission_code IN
 ('business.sales.report.read.own','business.sales.report.read.store','business.sales.report.read.all','business.sales.ranking.read.store'))=4
 AND EXISTS(SELECT 1 FROM auth_authorization_migration WHERE migration_id='20261228_sales_report_authorization'),1,0);
