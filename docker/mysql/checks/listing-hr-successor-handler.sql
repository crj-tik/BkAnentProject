-- 受管安装只核结构，不由不完整旧行推断当前授权。
SELECT COUNT(*)=1
 AND SUM(t.engine='InnoDB'
   AND (SELECT GROUP_CONCAT(c.column_name ORDER BY c.ordinal_position SEPARATOR ',') FROM information_schema.columns c
     WHERE c.table_schema=DATABASE() AND c.table_name=t.table_name)
      ='member_kind,stable_id,case_ref,version_no,target_digest,member_id,listing_id,original_actor,original_broker,original_store,previous_effect,previous_actor,previous_broker,next_actor,next_broker,source_digest,prepared_id,effect_id'
   AND (SELECT COUNT(*) FROM information_schema.table_constraints k WHERE k.table_schema=DATABASE() AND k.table_name=t.table_name AND k.constraint_type='PRIMARY KEY')=1
   AND (SELECT COUNT(*) FROM information_schema.table_constraints k WHERE k.table_schema=DATABASE() AND k.table_name=t.table_name AND k.constraint_type='UNIQUE')=4
   AND (SELECT COUNT(*) FROM information_schema.table_constraints k WHERE k.table_schema=DATABASE() AND k.table_name=t.table_name AND k.constraint_type='FOREIGN KEY')=1
   AND (SELECT COUNT(*) FROM information_schema.table_constraints k WHERE k.table_schema=DATABASE() AND k.table_name=t.table_name AND k.constraint_type='CHECK' AND k.enforced='YES')=1)=1
FROM information_schema.tables t WHERE t.table_schema=DATABASE() AND t.table_name='listing_hr_successor_handler';
