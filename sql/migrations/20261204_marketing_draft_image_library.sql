-- Target: bk_marketing. The generated success remains the immutable v1 and ownership anchor.
-- Edits only append metadata and bytes; the existing publication table remains the current pointer.
CREATE TABLE IF NOT EXISTS marketing_draft_image_edit (
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    saved_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (image_uuid, image_revision),
    CONSTRAINT fk_mdie_origin FOREIGN KEY (image_uuid) REFERENCES marketing_draft_image_success(image_uuid),
    CONSTRAINT ck_mdie_revision CHECK (image_revision > 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_draft_image_edit_content (
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    png_bytes MEDIUMBLOB NOT NULL,
    PRIMARY KEY (image_uuid, image_revision),
    CONSTRAINT fk_mdiec_edit FOREIGN KEY (image_uuid, image_revision)
        REFERENCES marketing_draft_image_edit(image_uuid, image_revision),
    CONSTRAINT ck_mdiec_byte_length CHECK (OCTET_LENGTH(png_bytes) BETWEEN 45 AND 1048576)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- No share row means OWNER. A row authorizes the evidenced organization, not a version or channel.
CREATE TABLE IF NOT EXISTS marketing_draft_image_share (
    image_uuid CHAR(36) NOT NULL PRIMARY KEY,
    share_scope VARCHAR(8) NOT NULL,
    scope_id BIGINT NOT NULL,
    KEY ix_mdis_scope (share_scope, scope_id, image_uuid),
    CONSTRAINT fk_mdis_share_publication FOREIGN KEY (image_uuid) REFERENCES marketing_draft_image_publication(image_uuid),
    CONSTRAINT ck_mdis_share_scope CHECK (share_scope IN ('STORE', 'COMPANY') AND scope_id > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- Record a superseded pointer before switching the current pointer, including pre-migration v1 publications.
CREATE TABLE IF NOT EXISTS marketing_draft_image_publication_history (
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_user_id BIGINT NOT NULL,
    published_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (image_uuid, image_revision),
    CONSTRAINT fk_mdiph_publication FOREIGN KEY (image_uuid) REFERENCES marketing_draft_image_publication(image_uuid),
    CONSTRAINT ck_mdiph_revision CHECK (image_revision > 0 AND owner_user_id > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
