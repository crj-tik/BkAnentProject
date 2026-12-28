-- 观察窗口、真实交付和反馈只保留唯一原件，不以覆盖反馈或新增重复任务替代修订。
SELECT IF(
 (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN
 ('business_experience_theme','business_experience_revision','business_experience_governance','business_experience_session',
  'business_experience_window','business_experience_turn','business_experience_question','business_experience_delivery',
  'business_experience_feedback','business_experience_feedback_request','business_experience_analysis_job'))=11
 AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='business_experience_window'
   AND INDEX_NAME='uq_experience_active_window' AND NON_UNIQUE=0)=3
 AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE()
   AND TABLE_NAME='business_experience_feedback_request' AND REFERENCED_TABLE_NAME='business_experience_feedback')=2,1,0);
