-- 经营事件运行账号仅获得新增三张本域事件账的实际读写权限；不授删除、DDL 或跨域权限。
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_sales_report_event_clock TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_sales_report_event_inbox TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_sales_report_event_task TO 'platform_operations_app'@'%';
