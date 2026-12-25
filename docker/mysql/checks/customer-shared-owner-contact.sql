SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_person_shared_contact')=6
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_person_shared_contact_change')=18
 AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='customer_person_shared_contact_change' AND index_name='PRIMARY')='actor_user_id,request_id'
 AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='customer_person_shared_contact_change' AND index_name='uk_shared_contact_person_version' AND non_unique=0)='person_id,resulting_version',1,0);
