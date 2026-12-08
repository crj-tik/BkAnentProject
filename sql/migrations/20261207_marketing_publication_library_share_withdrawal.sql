-- Target: bk_marketing. A library share withdrawal is independent of a marketing use authorization.
CREATE TABLE IF NOT EXISTS marketing_publication_library_share_withdrawal (
    withdrawal_id CHAR(36) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    withdrawn_by BIGINT NOT NULL,
    previous_scope VARCHAR(16) NOT NULL,
    previous_scope_id BIGINT NOT NULL,
    withdrawn_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (withdrawal_id),
    KEY idx_library_share_withdrawal_image (image_uuid, withdrawn_at),
    CONSTRAINT ck_library_share_withdrawal_scope CHECK (previous_scope IN ('STORE', 'COMPANY'))
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
