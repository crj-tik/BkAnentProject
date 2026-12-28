SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
   AND table_name IN ('customer_actual_viewing_item','customer_temporary_actual_viewing_item','customer_actual_viewing_feedback','customer_temporary_actual_viewing_feedback') AND column_name='rating' AND is_nullable='YES' AND data_type='tinyint')=4
 AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
   AND table_name IN ('customer_actual_viewing_item','customer_temporary_actual_viewing_item','customer_actual_viewing_feedback','customer_temporary_actual_viewing_feedback') AND constraint_name IN ('ck_viewing_item_rating','ck_temp_view_item_rating','ck_viewing_feedback_rating','ck_temp_view_feedback_rating') AND constraint_type='CHECK')=4
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
   AND table_name IN ('customer_actual_viewing_feedback','customer_temporary_actual_viewing_feedback')
   AND column_name='patch_mask' AND is_nullable='YES' AND data_type='tinyint')=2
 AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
   AND table_name IN ('customer_actual_viewing_feedback','customer_temporary_actual_viewing_feedback')
   AND constraint_name IN ('ck_view_feedback_patch','ck_temp_feedback_patch') AND constraint_type='CHECK')=2,1,0);
