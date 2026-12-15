-- 站内通知完成有独立回执，不能写成站外下架；不回填原状态。
ALTER TABLE marketing_publication_right_loss DROP CONSTRAINT ck_marketing_right_loss_disposition;
ALTER TABLE marketing_publication_right_loss ADD CONSTRAINT ck_marketing_right_loss_disposition CHECK (
    (status IN ('PENDING','MANUAL_REQUIRED') AND disposition_evidence IS NULL AND disposed_at IS NULL)
    OR (status IN ('COVERAGE_RESTORED','NOT_PUBLISHED','ALREADY_ABSENT','COMPLIANT_REPLACEMENT',
                   'IMAGE_REMOVED','VERSION_RETAINED_HIDDEN')
        AND disposition_evidence IS NOT NULL AND CHAR_LENGTH(TRIM(disposition_evidence)) > 0
        AND disposed_at IS NOT NULL AND disposed_at >= loss_instant)
    OR (status = 'NOTICE_COMPLETED' AND disposition_evidence IS NOT NULL
        AND disposition_evidence REGEXP '^station:[1-9][0-9]{0,18}$'
        AND disposed_at IS NOT NULL AND disposed_at >= loss_instant)
);
