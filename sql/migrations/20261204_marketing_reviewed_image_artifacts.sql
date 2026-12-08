-- Target: bk_marketing. Frozen rendered bytes belong to one draft revision, not the current image pointer.
CREATE TABLE IF NOT EXISTS marketing_reviewed_image_artifact (
    content_id VARCHAR(40) NOT NULL,
    draft_revision BIGINT NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    image_version BIGINT NOT NULL,
    source_hash CHAR(64) NOT NULL,
    rendered_hash CHAR(64) NOT NULL,
    png_bytes MEDIUMBLOB NOT NULL,
    PRIMARY KEY (content_id,draft_revision,image_uuid),
    CONSTRAINT fk_reviewed_image_revision FOREIGN KEY (content_id,draft_revision)
        REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
    CONSTRAINT ck_reviewed_image_version CHECK (image_version > 0),
    CONSTRAINT ck_reviewed_image_bytes CHECK (OCTET_LENGTH(png_bytes) BETWEEN 1 AND 8388608)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
