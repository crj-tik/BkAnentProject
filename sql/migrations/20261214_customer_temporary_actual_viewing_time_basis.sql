-- 保留旧预约事实和原时间分类，不补写新计数资格或异常说明。
ALTER TABLE customer_temporary_actual_viewing_item
    MODIFY COLUMN time_basis VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ADD COLUMN business_count_eligible BOOLEAN NULL,
    ADD COLUMN anomaly_reason VARCHAR(1000) NULL,
    DROP CHECK ck_temp_viewing_basis,
    ADD CONSTRAINT ck_temp_viewing_count CHECK (
        (business_count_eligible IS NULL AND anomaly_reason IS NULL AND time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL'))
        OR (business_count_eligible IS NOT NULL AND business_count_eligible=1 AND anomaly_reason IS NULL
            AND time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY'))
        OR (business_count_eligible IS NOT NULL AND business_count_eligible=0 AND time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
            AND anomaly_reason IS NOT NULL AND CHAR_LENGTH(TRIM(anomaly_reason))>0));
