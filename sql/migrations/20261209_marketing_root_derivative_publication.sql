-- First in-platform publication only. Not a library share or a channel-use right.
CREATE TABLE IF NOT EXISTS marketing_root_derivative_publication (
    publication_id CHAR(36) NOT NULL PRIMARY KEY,
    image_uuid CHAR(36) NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    title VARCHAR(120) NOT NULL,
    png_bytes MEDIUMBLOB NOT NULL,
    published_at TIMESTAMP(6) NOT NULL,
    UNIQUE KEY uq_root_derivative_first_publication (image_uuid),
    CONSTRAINT fk_root_derivative_publication_draft FOREIGN KEY (image_uuid) REFERENCES marketing_root_derivative_draft(image_uuid),
    CONSTRAINT ck_root_derivative_publication_snapshot CHECK (CHAR_LENGTH(TRIM(title))>0
        AND OCTET_LENGTH(png_bytes) BETWEEN 45 AND 1048576)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
