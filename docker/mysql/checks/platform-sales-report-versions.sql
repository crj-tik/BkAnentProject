SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='business_sales_report_head'
     AND column_name IN ('scope_key','business_month','scope_kind','company_id','scope_ref','store_org_id','store_business_id','latest_version'))=8
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='business_sales_report_version'
     AND column_name IN ('scope_key','version_no','report_id','previous_report_id','calculated_ms','rule_version','fact_watermark','report_json','source_refs_json'))=9
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='business_sales_report_request'
     AND column_name IN ('scope_key','actor_id','request_id','result_version'))=4
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='business_sales_report_version'
     AND index_name='PRIMARY' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='business_sales_report_request'
     AND index_name='PRIMARY' AND non_unique=0)=3
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='business_sales_report_refresh'
     AND column_name IN ('scope_key','projection_ref','projection_scope_key','classification_store_org','classification_store_business',
       'next_refresh_ms','lease_token','lease_until_ms','last_check_state'))=9
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='business_sales_report_refresh'
     AND column_name='projection_ref' AND non_unique=0)=1,1,0);
