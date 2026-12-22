-- 内部双图与单图共用已受理原键；不回填审批、原图或原期限。
ALTER TABLE marketing_hr_internal_case_mq_consent
    ADD COLUMN group_reviewer_id BIGINT NULL;
ALTER TABLE marketing_hr_internal_case_mq_consent ADD COLUMN group_preview_expires_ms BIGINT NULL;
ALTER TABLE marketing_hr_internal_case_mq_consent ADD COLUMN group_preview_revoked_ms BIGINT NULL;
ALTER TABLE marketing_hr_internal_case_mq_consent ADD CONSTRAINT ck_hr_internal_case_mq_group_scope CHECK(
        (group_reviewer_id IS NULL AND group_preview_expires_ms IS NULL AND group_preview_revoked_ms IS NULL)
        OR (group_reviewer_id>0 AND group_reviewer_id<>author_user_id AND group_reviewer_id<>operator_user_id
            AND group_preview_expires_ms>0 AND (group_preview_revoked_ms IS NULL OR group_preview_revoked_ms>0)));
ALTER TABLE marketing_hr_internal_case_mq_right DROP CONSTRAINT ck_hr_internal_case_mq_right;
ALTER TABLE marketing_hr_internal_case_mq_right ADD CONSTRAINT ck_hr_internal_case_mq_right_v2
    CHECK(part IN ('BODY','IMAGE','IMAGE2') AND reviewer_id>0 AND expires_epoch>0 AND
           ((revoked_by IS NULL AND revoked_epoch IS NULL) OR (revoked_by>0 AND revoked_epoch>0)));
ALTER TABLE marketing_hr_internal_case_mq_approval
    ADD COLUMN second_image_right_id CHAR(36) NULL;
ALTER TABLE marketing_hr_internal_case_mq_approval ADD COLUMN listing_source_proof_id CHAR(40) NULL;
ALTER TABLE marketing_hr_internal_case_mq_approval ADD COLUMN group_approved_ms BIGINT NULL;
ALTER TABLE marketing_hr_internal_case_mq_approval ADD CONSTRAINT fk_hr_internal_case_mq_approval_second FOREIGN KEY(second_image_right_id)
        REFERENCES marketing_hr_internal_case_mq_right(right_id);
ALTER TABLE marketing_hr_internal_case_mq_approval ADD CONSTRAINT ck_hr_internal_case_mq_group_approval CHECK(
        (second_image_right_id IS NULL AND listing_source_proof_id IS NULL AND group_approved_ms IS NULL)
        OR (second_image_right_id IS NOT NULL AND second_image_right_id<>image_right_id
             AND second_image_right_id<>body_right_id AND listing_source_proof_id IS NOT NULL AND group_approved_ms>0));
