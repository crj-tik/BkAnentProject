SELECT IF(
    (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
        AND TABLE_NAME IN ('marketing_application_body_work','marketing_application_body_link','marketing_application_target_binding','marketing_application_body_fingerprint')
        AND ENGINE='InnoDB')=4
    AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
        AND TABLE_NAME='marketing_application_body_fingerprint' AND INDEX_NAME='PRIMARY' AND NON_UNIQUE=0
        AND COLUMN_NAME IN ('company_id','body_sha256'))=2
    AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
        AND TABLE_NAME='marketing_application_body_work' AND COLUMN_NAME IN
        ('work_id','company_id','author_user_id','body_sha256','origin_kind','artifact_sha256',
        'generation_version','agent_session_sha256','confirmed_save_id','created_ms'))=10
    AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
        AND TABLE_NAME='marketing_application_body_link' AND COLUMN_NAME IN
        ('draft_id','draft_revision','company_id','owner_user_id','body_sha256','evidence_kind',
        'body_work_id','referenced_grant_id','recorded_ms'))=9
    AND (SELECT COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
        AND TABLE_NAME='marketing_application_body_link' AND REFERENCED_TABLE_NAME='marketing_workflow_draft_revision')=1
    AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
        AND TABLE_NAME='marketing_application_target_binding' AND COLUMN_NAME IN
        ('target_id','company_id','department_id','target_version','grant_version','confirmed_by','credential_epoch'))=7
    AND (SELECT COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
        AND TABLE_NAME='marketing_application_target_binding' AND REFERENCED_TABLE_NAME='marketing_independent_text_department_grant')=1,
    1,0);
