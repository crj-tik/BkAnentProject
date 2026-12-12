-- 私有导入不进入生成成功、图库发布、衍生链或营销用权台账。
CREATE TABLE IF NOT EXISTS marketing_private_image_import (
    image_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_user_id BIGINT NOT NULL,
    owner_slot SMALLINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    png_bytes MEDIUMBLOB NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (image_uuid),
    CONSTRAINT uq_mpim_owner_request UNIQUE (owner_user_id,request_id),
    CONSTRAINT uq_mpim_owner_slot UNIQUE (owner_user_id,owner_slot),
    CONSTRAINT ck_mpim_owner_slot CHECK (owner_user_id > 0 AND owner_slot BETWEEN 1 AND 32),
    CONSTRAINT ck_mpim_png_size CHECK (OCTET_LENGTH(png_bytes) BETWEEN 45 AND 1048576)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
