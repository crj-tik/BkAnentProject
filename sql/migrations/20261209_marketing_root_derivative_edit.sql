-- A private authoring revision never replaces the independently frozen published snapshot.
CREATE TABLE IF NOT EXISTS marketing_root_derivative_edit (
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    based_on_revision BIGINT NOT NULL,
    based_on_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    png_bytes MEDIUMBLOB NOT NULL,
    saved_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (image_uuid,image_revision),
    UNIQUE KEY uq_root_derivative_edit_request (image_uuid,request_id),
    CONSTRAINT fk_root_derivative_edit_draft FOREIGN KEY (image_uuid) REFERENCES marketing_root_derivative_draft(image_uuid),
    CONSTRAINT ck_root_derivative_edit_fields CHECK (based_on_revision>0 AND image_revision=based_on_revision+1
        AND OCTET_LENGTH(png_bytes) BETWEEN 45 AND 1048576)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
