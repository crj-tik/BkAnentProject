-- 新实看保存 Listing 分类；旧事实没有该观察证据，保留 NULL。
ALTER TABLE customer_actual_viewing_item
    ADD COLUMN time_basis VARCHAR(40) NULL,
    ADD COLUMN anomaly_reason VARCHAR(1000) NULL,
    ADD CONSTRAINT ck_formal_viewing_time_basis CHECK ((time_basis IS NULL AND anomaly_reason IS NULL)
        OR (time_basis IS NOT NULL AND time_basis IN ('ON_SALE_AT_CHECK','BEFORE_SIGNING_APPROVAL','SIGNING_APPROVAL_DAY')
            AND anomaly_reason IS NULL)
        OR (time_basis IS NOT NULL AND time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
            AND anomaly_reason IS NOT NULL AND CHAR_LENGTH(TRIM(anomaly_reason))>0));
