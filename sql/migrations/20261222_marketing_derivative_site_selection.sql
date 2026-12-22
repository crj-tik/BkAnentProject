-- 站内确切衍生成品可单独选用；原图外键保持，私有稿不成为营销素材。
CREATE TABLE IF NOT EXISTS marketing_draft_derivative_selection (
    draft_content_id VARCHAR(40) NOT NULL,
    draft_revision_no BIGINT NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    selected_image_revision BIGINT NOT NULL,
    selected_image_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    selected_by BIGINT NOT NULL,
    selected_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY(draft_content_id,draft_revision_no,image_uuid),
    CONSTRAINT fk_mdds_marketing_draft FOREIGN KEY(draft_content_id,draft_revision_no)
        REFERENCES marketing_workflow_draft_revision(content_id,revision_no),
    CONSTRAINT fk_mdds_derivative_publication FOREIGN KEY(image_uuid)
        REFERENCES marketing_root_derivative_publication(image_uuid),
    CONSTRAINT ck_mdds_exact_edition CHECK(selected_image_revision=1 AND selected_by>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
