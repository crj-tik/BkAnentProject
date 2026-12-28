-- 核对三张专用经营事件账精确九项权限，来源只读账号不接触事件账。
SELECT IF(
 (SELECT COUNT(*) FROM information_schema.table_privileges WHERE grantee='''platform_operations_app''@''%''' AND table_schema='bk_platform_operations' AND table_name IN ('business_sales_report_event_clock','business_sales_report_event_inbox','business_sales_report_event_task') AND privilege_type IN ('SELECT','INSERT','UPDATE') AND is_grantable='NO')=9
 AND (SELECT COUNT(*) FROM information_schema.table_privileges WHERE grantee='''platform_operations_app''@''%''' AND table_schema='bk_platform_operations' AND table_name IN ('business_sales_report_event_clock','business_sales_report_event_inbox','business_sales_report_event_task'))=9
 AND NOT EXISTS (SELECT 1 FROM information_schema.table_privileges WHERE grantee='''platform_operations_source_ro''@''%''' AND table_schema='bk_platform_operations' AND table_name IN ('business_sales_report_event_clock','business_sales_report_event_inbox','business_sales_report_event_task')),
 1,0);
