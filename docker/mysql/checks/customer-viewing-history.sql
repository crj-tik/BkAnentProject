SELECT IF(
 (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN
  ('customer_viewing_history_case','customer_viewing_history_revision','customer_viewing_history_occurrence',
   'customer_viewing_history_action','customer_viewing_history_decision','customer_viewing_history_sealed_item',
   'customer_viewing_history_operator_guard','customer_viewing_history_month_correction','customer_viewing_history_month_report_version'))=9
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
  AND table_name='customer_viewing_history_case' AND index_name='idx_viewing_history_owner')=5
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
  AND table_name='customer_viewing_history_sealed_item' AND index_name='idx_viewing_history_projection')=4,1,0);
