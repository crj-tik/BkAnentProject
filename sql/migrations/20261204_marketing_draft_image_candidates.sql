-- Target database: bk_marketing. Apply after marketing-workflow-drafts-20261203-v1.
-- A batch's origin never changes. An independent batch may have a listing but never has a draft.
CREATE TABLE IF NOT EXISTS marketing_draft_image_batch (
    batch_id CHAR(36) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    listing_id BIGINT NULL,
    draft_content_id VARCHAR(40) NULL,
    draft_revision_no BIGINT NULL,
    draft_content_hash CHAR(64) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (batch_id),
    KEY ix_mdib_draft (draft_content_id, draft_revision_no, owner_user_id),
    CONSTRAINT fk_mdib_draft_revision FOREIGN KEY (draft_content_id, draft_revision_no)
        REFERENCES marketing_workflow_draft_revision(content_id, revision_no),
    CONSTRAINT ck_mdib_owner CHECK (owner_user_id > 0),
    CONSTRAINT ck_mdib_listing CHECK (listing_id IS NULL OR listing_id > 0),
    CONSTRAINT ck_mdib_origin CHECK (
        (draft_content_id IS NULL AND draft_revision_no IS NULL AND draft_content_hash IS NULL)
        OR (draft_content_id IS NOT NULL AND draft_revision_no IS NOT NULL AND draft_revision_no > 0
            AND draft_content_hash IS NOT NULL AND listing_id IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- Only accepted worker successes. This is not a selection, asset publication, or approval table.
CREATE TABLE IF NOT EXISTS marketing_draft_image_success (
    batch_id CHAR(36) NOT NULL,
    item_id CHAR(36) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (batch_id, item_id),
    UNIQUE KEY uk_mdis_image (image_uuid),
    CONSTRAINT fk_mdis_batch FOREIGN KEY (batch_id) REFERENCES marketing_draft_image_batch(batch_id),
    CONSTRAINT ck_mdis_image_revision CHECK (image_revision > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
