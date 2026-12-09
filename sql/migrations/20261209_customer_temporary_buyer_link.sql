-- Append-only pointer. Historical temporary trips and their owners are not moved or copied.
CREATE TABLE IF NOT EXISTS customer_temporary_buyer_link (
    temporary_buyer_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    formal_profile_id BIGINT NOT NULL,
    identity_attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    identity_revision BIGINT NOT NULL,
    linked_ms BIGINT NOT NULL,
    PRIMARY KEY (temporary_buyer_ref),
    UNIQUE KEY uk_temp_buyer_link_owned (temporary_buyer_ref,owner_user_id),
    KEY idx_temp_buyer_link_formal (formal_profile_id,owner_user_id),
    CONSTRAINT fk_temp_buyer_link_owner FOREIGN KEY (temporary_buyer_ref,owner_user_id)
        REFERENCES customer_temporary_buyer_owner(buyer_ref,owner_user_id),
    CONSTRAINT fk_temp_buyer_link_formal FOREIGN KEY (formal_profile_id) REFERENCES customer_profile(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS customer_temporary_buyer_link_receipt (
    owner_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    temporary_buyer_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (owner_user_id,request_id),
    CONSTRAINT fk_temp_buyer_link_receipt FOREIGN KEY (temporary_buyer_ref,owner_user_id)
        REFERENCES customer_temporary_buyer_link(temporary_buyer_ref,owner_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
