SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN
      ('business_sales_report_event_clock','business_sales_report_event_inbox','business_sales_report_event_task') AND engine='InnoDB')=3
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='business_sales_report_event_clock')=3
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='business_sales_report_event_inbox')=10
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='business_sales_report_event_task')=7
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='business_sales_report_head'
      AND index_name='idx_sales_event_registered_period'
      AND ((seq_in_index=1 AND column_name='company_id') OR (seq_in_index=2 AND column_name='business_month') OR (seq_in_index=3 AND column_name='scope_key')))=3
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='business_sales_report_event_task'
      AND index_name='idx_sales_event_task_due' AND seq_in_index=1 AND column_name='next_due_ms')=1,
    1,0);
