-- A private restoration never rebinds or overwrites its original draft or frozen publication.
CREATE TABLE IF NOT EXISTS marketing_derivative_draft_restoration (
    restored_uuid CHAR(36) NOT NULL PRIMARY KEY,
    original_uuid CHAR(36) NOT NULL,
    prior_revocation_id VARCHAR(36) NOT NULL,
    CONSTRAINT fk_deriv_restore_result FOREIGN KEY (restored_uuid) REFERENCES marketing_root_derivative_draft(image_uuid),
    CONSTRAINT fk_deriv_restore_original FOREIGN KEY (original_uuid) REFERENCES marketing_root_derivative_draft(image_uuid),
    CONSTRAINT fk_deriv_restore_revocation FOREIGN KEY (prior_revocation_id)
        REFERENCES marketing_derivative_root_revocation(revocation_id),
    CONSTRAINT ck_deriv_restore_distinct CHECK (restored_uuid<>original_uuid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
