-- 只记录真站内展示和原作废通知回执；不回填、不开默认角色权限。
CREATE TABLE IF NOT EXISTS marketing_trade_case_site_display (
    display_id CHAR(36) NOT NULL PRIMARY KEY,
    decision_id CHAR(36) NOT NULL,
    command_id CHAR(36) NOT NULL,
    command_hash CHAR(64) NOT NULL,
    snapshot_hash CHAR(64) NOT NULL,
    publisher_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    author_id BIGINT NOT NULL,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    basis_ref VARCHAR(84) NOT NULL,
    shown_at_ms BIGINT NOT NULL,
    void_confirmation_id CHAR(36) NULL,
    notice_id BIGINT NULL,
    CONSTRAINT uq_trade_case_site_decision UNIQUE(decision_id),
    CONSTRAINT uq_trade_case_site_command UNIQUE(publisher_id,command_id),
    CONSTRAINT fk_trade_case_site_decision FOREIGN KEY(decision_id) REFERENCES marketing_hr_internal_case_mq_approval(decision_id),
    CONSTRAINT ck_trade_case_site_original CHECK(publisher_id>0 AND publisher_id<>author_id AND department_id>0
        AND company_id>0 AND author_id>0 AND listing_id>0 AND listing_version>=0 AND shown_at_ms>0),
    CONSTRAINT ck_trade_case_site_notice CHECK((void_confirmation_id IS NULL AND notice_id IS NULL)
        OR (void_confirmation_id IS NOT NULL AND notice_id IS NOT NULL AND notice_id>0))
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
