-- 预约原行保留；自动处分单列，不复用手工取消的操作者或请求键。
CREATE TABLE IF NOT EXISTS listing_signing_appointment_cancellation (
    source_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    appointment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    approval_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    appointment_actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    planned_ms BIGINT NOT NULL,
    cancelled_ms BIGINT NOT NULL,
    cutoff_ms BIGINT NOT NULL,
    notice_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (source_type,appointment_id),
    KEY idx_lsac_approval (approval_id,listing_id,source_type),
    KEY idx_lsac_notice (notice_status,cancelled_ms,appointment_actor_user_id),
    CONSTRAINT fk_lsac_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT fk_lsac_approval FOREIGN KEY (approval_id) REFERENCES listing_signing_approval(approval_id),
    CONSTRAINT ck_lsac_time CHECK (source_type IN ('FORMAL','TEMPORARY') AND cancelled_ms>0
        AND cutoff_ms>cancelled_ms AND planned_ms>=cutoff_ms),
    CONSTRAINT ck_lsac_notice CHECK (notice_status IN ('PENDING','DELIVERED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
