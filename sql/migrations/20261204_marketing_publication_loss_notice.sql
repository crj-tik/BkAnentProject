-- Internal scan positions and acknowledgments only; no notification is sent by this migration.
CREATE TABLE IF NOT EXISTS marketing_publication_loss_scan (
    scan_name VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    scan_version BIGINT NOT NULL DEFAULT 0,
    revoked_at TIMESTAMP(6) NULL,
    right_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    attempt_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    loss_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    CONSTRAINT ck_publication_loss_scan_version CHECK (scan_version >= 0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS marketing_publication_loss_notice (
    loss_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recipient_user_id BIGINT NOT NULL,
    acknowledged_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (loss_id,recipient_user_id),
    CONSTRAINT ck_publication_loss_notice_recipient CHECK (recipient_user_id > 0)
) ENGINE=InnoDB;
