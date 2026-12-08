-- Target: bk_marketing. Only explicit upgrades of an already published image emit an event.
CREATE TABLE IF NOT EXISTS marketing_publication_image_upgrade (
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (image_uuid, image_revision)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

-- One exact image reference per frozen task, including resend tasks that reuse an existing plan ID.
CREATE TABLE IF NOT EXISTS marketing_publication_plan_image_ref (
    task_id VARCHAR(128) NOT NULL,
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    content_id VARCHAR(40) NOT NULL,
    content_revision BIGINT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    platform VARCHAR(32) NOT NULL,
    account_id BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    plan_id VARCHAR(128) NOT NULL,
    plan_version BIGINT NOT NULL,
    snapshot_hash CHAR(64) NOT NULL,
    PRIMARY KEY (task_id, image_uuid),
    KEY idx_marketing_plan_image_revision (image_uuid, image_revision)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

-- A receipt for a successfully sent notice, not a delivery claim or an attempt record.
CREATE TABLE IF NOT EXISTS marketing_publication_image_notice (
    notice_id CHAR(36) NOT NULL PRIMARY KEY,
    recipient_user_id BIGINT NOT NULL,
    sent_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
