-- A prepared resend references its original NOT_PUBLISHED decision, but is not a delivery attempt.
-- Existing plans are intentionally not backfilled: a historical wait payload is not an authority.
CREATE TABLE IF NOT EXISTS marketing_publication_resend_origin (
    task_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    correction_id CHAR(36) NOT NULL,
    PRIMARY KEY (task_id),
    KEY idx_marketing_resend_origin_correction (correction_id),
    CONSTRAINT fk_marketing_resend_origin_task FOREIGN KEY (task_id)
        REFERENCES marketing_publication_workflow (task_id),
    CONSTRAINT fk_marketing_resend_origin_review FOREIGN KEY (correction_id)
        REFERENCES marketing_publication_delivery_correction (correction_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
