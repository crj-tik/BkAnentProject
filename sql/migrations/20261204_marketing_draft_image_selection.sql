-- Target: bk_marketing. A successful generation remains private until explicitly published in the material library.
CREATE TABLE IF NOT EXISTS marketing_draft_image_publication (
    image_uuid CHAR(36) NOT NULL PRIMARY KEY,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_user_id BIGINT NOT NULL,
    published_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_draft_image_publication_origin FOREIGN KEY (image_uuid) REFERENCES marketing_draft_image_success(image_uuid),
    CONSTRAINT ck_draft_image_publication_version CHECK (image_revision > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS marketing_draft_image_selection (
    draft_content_id VARCHAR(40) NOT NULL,
    draft_revision_no BIGINT NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    selected_image_revision BIGINT NOT NULL,
    selected_image_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    selected_by BIGINT NOT NULL,
    selected_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (draft_content_id, draft_revision_no, image_uuid),
    CONSTRAINT fk_draft_image_selection_draft FOREIGN KEY (draft_content_id, draft_revision_no)
        REFERENCES marketing_workflow_draft_revision(content_id, revision_no),
    CONSTRAINT fk_draft_image_selection_publication FOREIGN KEY (image_uuid) REFERENCES marketing_draft_image_publication(image_uuid),
    CONSTRAINT ck_draft_image_selection_version CHECK (selected_image_revision > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
