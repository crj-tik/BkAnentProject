CREATE TABLE marketing_draft_image_edit (
    image_uuid CHAR(36) NOT NULL REFERENCES marketing_draft_image_success(image_uuid),
    image_revision BIGINT NOT NULL CHECK (image_revision > 1),
    image_hash CHAR(64) NOT NULL,
    saved_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (image_uuid, image_revision)
);
CREATE TABLE marketing_draft_image_edit_content (
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    png_bytes BLOB NOT NULL CHECK (OCTET_LENGTH(png_bytes) BETWEEN 45 AND 1048576),
    PRIMARY KEY (image_uuid, image_revision),
    FOREIGN KEY (image_uuid, image_revision) REFERENCES marketing_draft_image_edit(image_uuid, image_revision)
);
CREATE TABLE marketing_draft_image_share (
    image_uuid CHAR(36) PRIMARY KEY REFERENCES marketing_draft_image_publication(image_uuid),
    share_scope VARCHAR(8) NOT NULL CHECK (share_scope IN ('STORE', 'COMPANY')),
    scope_id BIGINT NOT NULL CHECK (scope_id > 0)
);
CREATE TABLE marketing_draft_image_publication_history (
    image_uuid CHAR(36) NOT NULL REFERENCES marketing_draft_image_publication(image_uuid),
    image_revision BIGINT NOT NULL CHECK (image_revision > 0),
    image_hash CHAR(64) NOT NULL,
    owner_user_id BIGINT NOT NULL CHECK (owner_user_id > 0),
    published_at TIMESTAMP NOT NULL,
    PRIMARY KEY (image_uuid, image_revision)
);
CREATE TABLE marketing_publication_image_upgrade (
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (image_uuid, image_revision)
);
