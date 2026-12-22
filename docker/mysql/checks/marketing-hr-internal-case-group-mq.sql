SELECT (
 DATABASE()='bk_marketing'
 AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND ((TABLE_NAME='marketing_hr_internal_case_mq_consent' AND COLUMN_NAME IN
        ('group_reviewer_id','group_preview_expires_ms','group_preview_revoked_ms')) OR
        (TABLE_NAME='marketing_hr_internal_case_mq_approval' AND COLUMN_NAME IN
        ('second_image_right_id','listing_source_proof_id','group_approved_ms'))))=6
 AND (SELECT COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
      AND CONSTRAINT_NAME='fk_hr_internal_case_mq_approval_second')=1
);
