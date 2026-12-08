CREATE TABLE marketing_publication_image_upgrade (
    image_uuid CHAR(36) NOT NULL,
    image_revision BIGINT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    PRIMARY KEY (image_uuid,image_revision)
);
CREATE TABLE marketing_publication_image_notice (
    notice_id CHAR(36) PRIMARY KEY,
    recipient_user_id BIGINT NOT NULL
);
