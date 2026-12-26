SELECT IF(
 (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
  AND table_name IN ('auth_hr_inventory_attempt','auth_hr_inventory_page','auth_hr_inventory_anchor'))=3
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
   AND table_name='auth_hr_inventory_attempt' AND column_name IN ('target_evidence','last_checked_epoch','failure_code','verified_epoch'))=4
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
   AND table_name='auth_hr_inventory_page'
   AND column_name IN ('attempt_id','family_no','page_offset','verified_epoch','source_page'))=5
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
   AND table_name='auth_hr_inventory_attempt' AND referenced_table_name='auth_hr_review_command')=2
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
   AND table_name='auth_hr_inventory_page' AND referenced_table_name='auth_hr_inventory_attempt')=1
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
   AND table_name='auth_hr_inventory_anchor' AND referenced_table_name='auth_hr_inventory_attempt')=1,1,0);
