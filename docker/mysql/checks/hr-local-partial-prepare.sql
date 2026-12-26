SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_local_partial_scope')=20
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_local_partial_page')=7
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_local_partial_member')=6
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_local_partial_resource')=5
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_local_partial_page_resource')=6
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='hr_local_partial_resource'
  AND non_unique=0 AND column_name='active_slot')=1
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='hr_local_partial_scope'
  AND non_unique=0 AND column_name='active_slot')=1 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='hr_local_partial_scope'
 AND index_name='idx_hr_partial_recipient' AND column_name='recipient_id' AND seq_in_index=1)=1,1,0);
