-- Media-owned ledger. Apply via the managed manifest with the migration administrator.
-- Runtime needs only SELECT/INSERT/UPDATE on these four tables; no grants are applied here.
-- Prompts and signed, task-scoped permits are private; restrict DB and backup access.
CREATE DATABASE IF NOT EXISTS bk_media CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
USE bk_media;

CREATE TABLE IF NOT EXISTS media_image_batch (
    batch_id VARCHAR(36) NOT NULL,
    bound_batch BOOLEAN NOT NULL,
    request_json TEXT NOT NULL,
    permit_json TEXT NOT NULL,
    admitted_at_ms BIGINT NOT NULL,
    result_json TEXT NOT NULL,
    claim_token VARCHAR(36) NULL,
    PRIMARY KEY (batch_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS media_image_batch_item (
    batch_id VARCHAR(36) NOT NULL,
    item_index INT NOT NULL,
    item_id VARCHAR(36) NOT NULL,
    image_uuid VARCHAR(36) NOT NULL,
    image_version BIGINT NOT NULL,
    angle VARCHAR(100) NOT NULL,
    item_status VARCHAR(32) NOT NULL,
    asset_url TEXT NULL,
    sha256 CHAR(64) NULL,
    PRIMARY KEY (batch_id, item_index),
    UNIQUE KEY uk_media_item_id (item_id),
    UNIQUE KEY uk_media_image_uuid (image_uuid),
    UNIQUE KEY uk_media_source_image (batch_id, image_uuid),
    CONSTRAINT fk_media_item_batch FOREIGN KEY (batch_id) REFERENCES media_image_batch (batch_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS media_image_attempt (
    batch_id VARCHAR(36) NOT NULL,
    item_index INT NOT NULL,
    attempt_number INT NOT NULL,
    started_at_ms BIGINT NOT NULL,
    finished_at_ms BIGINT NULL,
    outcome VARCHAR(32) NOT NULL,
    PRIMARY KEY (batch_id, item_index, attempt_number),
    CONSTRAINT fk_media_attempt_item FOREIGN KEY (batch_id, item_index)
        REFERENCES media_image_batch_item (batch_id, item_index),
    CONSTRAINT ck_media_attempt_number CHECK (attempt_number BETWEEN 1 AND 4)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS media_image_batch_successor (
    source_batch_id VARCHAR(36) NOT NULL,
    source_image_uuid VARCHAR(36) NOT NULL,
    successor_batch_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (source_batch_id, source_image_uuid),
    UNIQUE KEY uk_media_successor_batch (successor_batch_id),
    CONSTRAINT fk_media_successor_source FOREIGN KEY (source_batch_id, source_image_uuid)
        REFERENCES media_image_batch_item (batch_id, image_uuid),
    CONSTRAINT fk_media_successor_batch FOREIGN KEY (successor_batch_id) REFERENCES media_image_batch (batch_id),
    CONSTRAINT ck_media_distinct_successor CHECK (source_batch_id <> successor_batch_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
