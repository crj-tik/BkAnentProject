SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_hr_partial_prepare_scope')=19
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_hr_partial_prepare_page')=7
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_hr_partial_prepare_item')=11
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_hr_partial_prepare_item'
 AND non_unique=0 AND column_name='active_slot')=1
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_hr_partial_prepare_scope'
 AND non_unique=0 AND column_name='active_slot')=1
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_hr_partial_prepare_scope'
 AND index_name='idx_customer_hr_partial_recipient' AND column_name='recipient_id' AND seq_in_index=1)=1,1,0);
