-- 安装检查只核结构；现有原键及旧历史由运行链按本人的原权限核对。
SELECT (
   DATABASE()='bk_marketing'
   AND (SELECT COUNT(*) FROM information_schema.TABLES
         WHERE TABLE_SCHEMA=DATABASE() AND ENGINE='InnoDB' AND TABLE_NAME IN
           ('marketing_hr_internal_case_mq_consent','marketing_hr_internal_case_mq_right',
            'marketing_hr_internal_case_mq_approval','marketing_hr_internal_case_mq_attempt'))=4
   AND (SELECT COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS
         WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_NAME IN
           ('fk_hr_internal_case_mq_right_consent','fk_hr_internal_case_mq_approval_consent',
            'fk_hr_internal_case_mq_approval_body','fk_hr_internal_case_mq_approval_image',
            'fk_hr_internal_case_mq_attempt_approval','fk_hr_internal_case_mq_native_attempt'))=6
   AND (SELECT COUNT(*) FROM information_schema.TRIGGERS
         WHERE TRIGGER_SCHEMA=DATABASE() AND EVENT_OBJECT_TABLE IN
           ('marketing_hr_internal_case_mq_consent','marketing_hr_internal_case_mq_right',
            'marketing_hr_internal_case_mq_approval','marketing_hr_internal_case_mq_attempt'))=0
 );
