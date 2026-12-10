-- 绑定一次已消费协作和既有签约流水，不创建第二套主位或状态机。
CREATE TABLE IF NOT EXISTS listing_signing_collaboration_registration (
    collaboration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    collaboration_version BIGINT NOT NULL,
    PRIMARY KEY (collaboration_id),
    UNIQUE KEY uk_sign_collab_registration_deal (signing_id),
    CONSTRAINT fk_sign_collab_registration_ref FOREIGN KEY (collaboration_id) REFERENCES listing_signing_collaboration(collaboration_id),
    CONSTRAINT fk_sign_collab_registration_deal FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id),
    CONSTRAINT ck_sign_collab_registration_version CHECK (collaboration_version > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
