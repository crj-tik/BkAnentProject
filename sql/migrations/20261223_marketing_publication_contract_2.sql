-- 历史申请不回填；只有经既有权限和全量核权的新 2.0 申请才可登记。
ALTER TABLE marketing_v2_publication_application
    ADD COLUMN contract_version VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
    ADD CONSTRAINT ck_mvpa_contract_version CHECK (contract_version IS NULL OR contract_version='2.0');
