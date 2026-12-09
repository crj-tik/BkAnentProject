-- Private authoring store. No row is a publication, share, or marketing use entitlement.
CREATE TABLE IF NOT EXISTS marketing_root_derivative_draft (
    image_uuid CHAR(36) NOT NULL PRIMARY KEY,
    creator_id BIGINT NOT NULL,
    request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_uuid CHAR(36) NOT NULL,
    source_revision BIGINT NOT NULL,
    source_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    direct_grant_id VARCHAR(36) NOT NULL,
    requested_use VARCHAR(500) NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    png_bytes MEDIUMBLOB NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    UNIQUE KEY uq_root_derivative_creator_request (creator_id,request_id),
    CONSTRAINT fk_root_derivative_draft_grant FOREIGN KEY (direct_grant_id) REFERENCES marketing_derivative_root_grant(grant_id),
    CONSTRAINT ck_root_derivative_draft_fields CHECK (creator_id>0 AND source_revision>0 AND image_uuid<>source_uuid
        AND OCTET_LENGTH(png_bytes) BETWEEN 45 AND 1048576)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
