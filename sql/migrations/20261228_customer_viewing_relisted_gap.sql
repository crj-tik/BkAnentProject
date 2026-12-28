-- 仅扩展原时间分类的约束；复挂牌后核实原间隙实际发生才可补登，旧事实不修改。
ALTER TABLE customer_actual_viewing_item
    DROP CHECK ck_formal_viewing_time_basis,
    ADD CONSTRAINT ck_formal_viewing_time_basis CHECK ((time_basis IS NULL AND anomaly_reason IS NULL)
        OR (time_basis IS NOT NULL AND time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY','RELISTED_GAP_VIEWING')
            AND anomaly_reason IS NULL)
        OR (time_basis IS NOT NULL AND time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
            AND anomaly_reason IS NOT NULL AND CHAR_LENGTH(TRIM(anomaly_reason))>0));

ALTER TABLE customer_temporary_actual_viewing_item
    DROP CHECK ck_temp_viewing_count,
    ADD CONSTRAINT ck_temp_viewing_count CHECK (
        (business_count_eligible IS NULL AND anomaly_reason IS NULL AND time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL'))
        OR (business_count_eligible IS NOT NULL AND business_count_eligible=1 AND anomaly_reason IS NULL
            AND time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY','RELISTED_GAP_VIEWING'))
        OR (business_count_eligible IS NOT NULL AND business_count_eligible=0 AND time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
            AND anomaly_reason IS NOT NULL AND CHAR_LENGTH(TRIM(anomaly_reason))>0));

ALTER TABLE customer_viewing_lifecycle_event
    DROP CHECK ck_view_lifecycle_class,
    ADD CONSTRAINT ck_view_lifecycle_class CHECK(event_kind='PROBLEM_NOTE' OR
      (time_basis IS NOT NULL AND business_count_eligible IS NOT NULL
       AND ((time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY','RELISTED_GAP_VIEWING')
              AND business_count_eligible=1 AND anomaly_reason IS NULL)
            OR (time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY' AND business_count_eligible=0
                AND anomaly_reason IS NOT NULL AND CHAR_LENGTH(TRIM(anomaly_reason))>0))));
