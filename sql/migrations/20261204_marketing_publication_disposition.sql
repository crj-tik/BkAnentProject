-- 1080: An exact successful attempt/image can lose coverage more than once. Each gap has one row.
-- The frozen target and original publisher come from the immutable delivery attempt/use, never current ownership.
CREATE TABLE IF NOT EXISTS marketing_publication_right_loss (
    loss_id CHAR(36) NOT NULL,
    attempt_id CHAR(36) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    loss_right_id VARCHAR(36) NOT NULL,
    loss_instant TIMESTAMP(6) NOT NULL,
    deadline TIMESTAMP(6) NOT NULL,
    status VARCHAR(32) NOT NULL,
    disposition_evidence VARCHAR(128) NULL,
    disposed_at TIMESTAMP(6) NULL,
    PRIMARY KEY (loss_id),
    UNIQUE KEY uk_marketing_right_loss_episode (attempt_id, image_uuid, loss_instant),
    KEY idx_marketing_right_loss_due (status, deadline, loss_id),
    CONSTRAINT fk_marketing_right_loss_use FOREIGN KEY (attempt_id, image_uuid)
        REFERENCES marketing_publication_delivery_use (attempt_id, image_uuid),
    CONSTRAINT ck_marketing_right_loss_disposition CHECK (
        (status IN ('PENDING','MANUAL_REQUIRED') AND disposition_evidence IS NULL AND disposed_at IS NULL)
        OR (status IN ('COVERAGE_RESTORED','NOT_PUBLISHED','ALREADY_ABSENT','COMPLIANT_REPLACEMENT',
                      'IMAGE_REMOVED','VERSION_RETAINED_HIDDEN')
            AND disposition_evidence IS NOT NULL AND CHAR_LENGTH(TRIM(disposition_evidence)) > 0
            AND disposed_at IS NOT NULL AND disposed_at >= loss_instant)
    ),
    CONSTRAINT ck_marketing_right_loss_deadline CHECK (deadline > loss_instant)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
