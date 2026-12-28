-- 平台运行账号仅补本域正式月报、经验账所需逐表权限；不授删除、DDL、schema级或跨域权限。
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_sales_report_head TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT ON bk_platform_operations.business_sales_report_version TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT ON bk_platform_operations.business_sales_report_request TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_sales_report_refresh TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_experience_theme TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_experience_revision TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT ON bk_platform_operations.business_experience_governance TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_experience_session TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_experience_window TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT ON bk_platform_operations.business_experience_turn TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT ON bk_platform_operations.business_experience_question TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT ON bk_platform_operations.business_experience_delivery TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT ON bk_platform_operations.business_experience_feedback TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT ON bk_platform_operations.business_experience_feedback_request TO 'platform_operations_app'@'%';
GRANT SELECT, INSERT, UPDATE ON bk_platform_operations.business_experience_analysis_job TO 'platform_operations_app'@'%';
