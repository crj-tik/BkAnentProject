SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_current')=5
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_transfer')=16
 AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_current' AND index_name='PRIMARY')='first_inquiry_id'
 AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_transfer' AND index_name='PRIMARY')='operator_user_id,request_id'
 AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='customer_buyer_project_transfer' AND index_name='uk_buyer_project_transfer_version' AND non_unique=0)='first_inquiry_id,resulting_version'
 AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE() AND constraint_type='CHECK'
      AND ((table_name='customer_hr_case_fence' AND constraint_name='ck_chr_case_project_kind')
        OR (table_name='customer_hr_case_reservation' AND constraint_name='ck_chr_reservation_project_kind')))=2,1,0);
