-- 受管结构门禁：已登记范围与随机引用唯一；不存用户凭证。
SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_sales_report_projection'
  AND column_name IN ('projection_ref','scope_key','performance_month','scope_kind','company_id','owner_actor','store_org','store_business','registered_ms'))=9
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_sales_report_projection')=9
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_sales_report_projection'
  AND index_name='uq_listing_sales_projection_scope' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_sales_report_projection'
  AND index_name='PRIMARY' AND column_name='projection_ref' AND non_unique=0)=1,1,0);
